# Conversation

## Transcript and app bar

Use a shared small Material 3 `TopAppBar` with Back, title, an optional
subtitle, and the end actions. As an explicit
conversation-only typography exception for dynamic chat titles, the chat title
uses 18/24sp (`FontWeight.Medium`, weight 500, `0sp` tracking) and
the subtitle uses default `labelMedium` (12/16sp, weight 500).
Keep each to one visible line with full accessible names. Untitled chats and
New Chat both use `New chat` (localized `composer_new`) so promoting a new chat
before its generated title arrives does not flash alternate placeholder copy.
Keep the top app bar, transcript and composer mounted across `NewChat -> Chat`
promotion. When the list confirms the same thread, keep the first bubble,
reply identity and reading position visible without another loading frame.
When the active
conversation's title changes in place (first generated title, manual rename, or
synced rename), run the [200ms subtle vertical shared-axis title crossfade](../shared/components.md#in-place-motion)
while keeping only the active title in heading semantics; switching chats,
entering share mode, resizing, and zero animation scale settle directly. In an existing chat,
More lists Find messages, Chat resources, and eligible Share
conversation before the divider and management actions.
The [Queue layout](composer.md#queue-and-stop) defines when Queue appears beside More.

In New Chat (including the wide welcome pane) and existing chats, show the
[composer selection](composer.md#per-chat-settings) under the title. Show
only the model name. Omit provider logos, reasoning effort and speed.
Align the model with the start of the title, followed by the optional
Project (**Model ⌄ · Project**). Use `OnSurface` for the enabled model
and its adjacent 16dp down chevron. Use `OnSurfaceVariant` for the
Project and a 2dp decorative dot with 4dp on each side. Show the dot
only between names. Changing or removing the Project keeps the model
aligned with the title.
When the model is unknown or the only selectable model is the selected
`Okou`, keep the Project subtitle alone if present. Keep a known selection
visible but disabled in `OnSurfaceVariant` without a chevron while the
catalog is unavailable.

Show both names in full when they fit. Reserve the separator and any
chevron. On overflow, ellipsize the Project at the end first. Shorten
the model only when it cannot fit alongside the Project ellipsis or a
narrower full Project name. Keep the heading and full accessible names.

Use one model button around both lines with a minimum 48 × 48dp target.
Keep the resting surface flat. Clip the [native ripple](../shared/components.md#press-hover-and-selection)
to the button's 8dp corners and use the same shape for keyboard focus.
Use the existing 4dp title gaps in the [shared app bar](../shared/layout-and-navigation.md#app-bars)
as horizontal padding inside the button, with 4dp above and below.
Preserve the text width and alignment as the model loads.
With Back, start both lines at 64dp, or 60dp below 360dp where the edge
inset follows Home at 8dp. Without Back, keep the 32/40dp text inset
in the respective two-pane layouts. Exclude selection mode and For You.

Check that “GPT 6.2 Sol” and “Okou Android” both fit at 360dp with Back
and More. Switch between short and long Projects and verify the model
stays at the leading edge even when it needs most of the row.
Check light and dark resting, pressed and disabled states, then verify
access at 320dp with 200% text, with and without Queue beside More.
Pressing the padded area opens Model directly. Back, Queue and More
retain independent targets.

Center the transcript in a column up to 768dp. Use 24dp side insets on
phones and 32dp at 600dp window width. Start the first item 24dp below
the top of the transcript, including when it is a queued activity group.
Use 20dp between ordinary messages. Keep a short transcript top-aligned.
Render user content in end-aligned `SurfaceContainerHigh` bubbles with 16dp
corners, up to 85% of the column width, with 16dp horizontal / 8dp vertical
padding. Use the full available text
width for replies. Body uses Material 3 default `bodyLarge` (16/24sp), H1 uses
`titleLarge` (22/28sp, weight 700), H2–H6 use `titleMedium` (16/24sp, weight
700), inline code stays in plain `Monospace` with body text, and paragraph gap
is 12dp. Wide tables scroll in their own frame with 14/20sp text, 8 × 12dp cell
padding, 12dp corners and `SurfaceContainerHigh` header.
Size each column from its header and one body sample at the current font
scale. Include bold text, monospace inline code, link labels, chat icons
and color swatches in the measurement. Wider values can wrap.
Allow 64–240dp including padding, with a 168dp minimum for inline images.
Use 240dp for a visible image artifact card so its thumbnail and chevron
leave room for the title and type at large font scales.
Give wider content more space and scroll the grid horizontally when it
outgrows the frame. Use `SurfaceContainerLow` on alternate body rows and
keep Find's `SecondaryContainer` highlight above the row treatment.

In interactive replies, put `Table` and a `Copy table` icon button in the
same fixed header as a [code card](#code-and-diagrams), outside the grid's
horizontal scroll. Keep the action available when a reply arrives before
the first send is confirmed. Share selection and preview stay read-only.
Copy only that table, including its header and empty cells,
with the reply's tab and line separators and permitted image descriptions
and links. Android 13+ supplies clipboard confirmation. On earlier versions
show `Table copied`. Show `Couldn’t copy table.` on failure.

Render visible user and Okou content, including JSON explicitly sent or
received, and show quota or model state in its own UI.

### Markdown formatting

- **Safe inline HTML:** Render attribute-free `<br>` as a line break in
  prose and table cells. A standalone `<br>` at the start of a block keeps
  its line break, and the next line follows normal Markdown parsing.
  Render paired `<b>` / `<strong>`, `<i>` / `<em>`,
  `<s>` / `<del>`, `<sup>`, `<sub>`, and `<kbd>` as native text styles.
  Use 75% text size for superscript and subscript, and medium-weight
  monospace for keyboard labels. Keep code, escapes, unknown tags, and unsafe
  or malformed markup as literal text.
- **Timestamps:** Render paired `<time datetime="…">` values in the app
  locale, device time zone, and system hour cycle. Match Web's qualified
  timestamp syntax with required seconds, optional fractional seconds, and
  `Z` or a colon-separated offset from `-23:59` through `+23:59`.
  When the attribute is missing or invalid, show the content between the
  tags. Refresh display, Copy, and Find when the format changes. Workspace
  Search uses the original label so its match ranges map to the source.
- **Color previews:** After a standalone six-digit `#RRGGBB` token in prose or
  a code span containing just that token, add a decorative 0.875em square
  with 3dp corners, a 1dp foreground-tinted border, and a 0.3em gap. Exclude
  link labels, image descriptions, and code blocks. Copy and search use
  the color text itself. The swatch stays visible in light and dark themes
  and on highlighted or selected backgrounds.
- **Extended links:** Show bare `www.` addresses as written, and open them
  over HTTPS when the domain has at least two labels after `www.`. Use the
  same punctuation and streaming boundaries as other bare URLs. Open
  explicit `mailto:` links and `<user@example.com>` autolinks
  in the system email app. Keep bare email addresses as plain text. In the
  share picker and preview, display the labels without activating links.

- **Strikethrough:** Support GFM double-tilde strikethrough (`~~text~~`) in
  assistant prose, lists, quotes, tables, and Personal Instructions. Keep
  single-tilde ranges (`~100 to ~200`) and single `~` characters inside URLs
  literal. Combine `Underline` and `LineThrough` on struck-through links so
  link affordance remains clear. Closed `~~…~~` wrappers around bare URLs can
  promote during streaming just like emphasis wrappers.
- **Task lists:** Support GFM read-only task lists (`- [x]`, `- [X]`, `- [ ]`,
  nested task lists, and ordered task lists `1. [x]`). Render 20dp Material
  Symbols Outlined `check_box` (`Primary`) and `check_box_outline_blank`
  (`OnSurfaceVariant`) aligned to the first text line height, keeping normal
  read-only colors rather than disabled checkbox alpha. Shift icons to
  `OnSecondaryContainer` under Find highlights. Replace the bullet on unordered
  task items and preserve the number before the icon on ordered task items.
  Expose localized `Completed` / `Not completed` state descriptions to TalkBack
  and emit `[x] ` / `[ ] ` (or `1. [x] `) when copying replies. In Personal
  Instructions, highlight `[x] ` / `[ ] ` markers in `Monospace` while keeping
  source offsets exact.
- **CJK emphasis and strikethrough flanking:** Pair `*` / `**` / `***` and
  `~~` markers adjacent to CJK characters or CJK/typographic punctuation
  (`前**「初稿」**后`, `前**「初稿**后`, `甲**终稿」**乙`, `开*(复核)*关`,
  `前~~「旧价」~~后`) with Web parity, while preserving code spans, fenced
  code, backslash escapes, link destinations, bare URLs, pure-ASCII literal
  markers (`file*.csv`, `a*(b)*c`), and incomplete streamed markers.
- **Blockquotes:** Render every assistant Markdown `BlockQuote` as a structured
  container with a full-height RTL-aware 2dp `OutlineVariant` start border,
  12dp start padding, and `OnSurfaceVariant` body text, supporting multi-line
  wraps, multi-paragraph quotes, nested quotes, headings, lists, tables, and
  fenced code blocks. Shift border and text to `OnSecondaryContainer` under
  Find highlights, and target inner blocks directly from workspace search.
  Preserve standalone card-only quote border omission so a quote containing
  only an artifact or action card renders without an orphan border.
- **Horizontal rules:** Render Markdown thematic breaks (`---`, `***`, `___`)
  as Material 3 `HorizontalDivider` (`OutlineVariant`, shifting to
  `OnSecondaryContainer` when highlighted) while retaining a readable separator
  in copied reply text.
- **LaTeX math** uses native typesetting in replies and read-only Share rows
  for single-line inline `\(…\)` and standalone display `\[…\]`, `$$…$$`,
  and closed `math` fences. Keep single-dollar currency,
  escaped openings, code examples, tag attributes, and link destinations
  literal. Inline formulas follow the surrounding text's baseline and font
  scale, including inside lists, quotes, and tables. Center display formulas
  and let wide ones scroll horizontally within the reply. Use surrounding
  text colors, including `OnSecondaryContainer` in Find and selected Share
  rows. Preserve readable LaTeX while a formula is incomplete or unavailable,
  and keep its source in TalkBack, Copy, and search. Retain the reading
  position when source is replaced by a rendered formula.

New chat uses a 68dp welcome avatar with a 22dp gap before the welcome
title. Title matches full-screen entry titles: `headlineMedium` (28/36sp,
weight 600) in regular height, with `bodyMedium` (14/20sp) supporting text
12dp below. In compact height use start-aligned `titleLarge` (22/28sp,
weight 600) welcome title without an avatar, 4dp to the body, and 12dp top
and bottom spacing. Show [input](composer.md#input-layout) independently of
the transcript's read state.

### Trigger sources

End-align the source row's content with the input-side bubble at up to 85% of
the transcript column width and 8dp from the bubble. Use a 16dp icon,
8dp gap and `bodyMedium` (14/20sp) in `OnSurfaceVariant`. Keep the
source title and generated trigger text on separate single lines,
ellipsizing and exposing the full text to TalkBack. Give any actual
source navigation a trailing 16dp `chevron_right` in an end-aligned
[inline text action](#inline-text-actions), extending its outline 8dp
into the end gutter while keeping the resting content aligned with the
bubble. A static source has only its icon and label at 28dp minimum
height. Back restores its position and focus.

| Source                    | Presentation and destination                                                                                                                                                                                                                                     |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Scheduled workflow        | `Scheduled trigger`, `Loop trigger`, or `One-time scheduled trigger` plus workflow name. Use concise localized trigger text in the bubble. Open the automation detail.                                                                                           |
| Manual run or debug       | `Manual trigger` or `Debug trigger` with workflow name. A workflow command typed by the user is ordinary message content.                                                                                                                                        |
| Workflow event            | `Event trigger` with workflow name for mail, GitHub, Google Calendar, Forms or Meet, Notion, and webhooks. Use visible event subject, name, or result in the bubble. Open the workflow source detail.                                                            |
| Another conversation      | `From chat` and title. Open the accessible originating turn. Show an available completed, failed or cancelled result for a run-finished trigger. Forwarded text and attachments wrap as regular user content.                                                    |
| External messages and MCP | Name the integration or client and any known conversation. Cover Slack, Discord, WeChat, Feishu, Lark, Teams, Telegram, GitHub, phone messages including WhatsApp, and MCP. Keep original text and attachments, and open a permitted source link when available. |
| Historical or unavailable | With missing specific type use `Workflow trigger` and original summary. Use static source if known unavailable. If navigation reveals the failure, show a transient conversation Snackbar.                                                                       |

Use confirmed delivered records. Queued triggers appear in Queue and a
skipped trigger creates no source row. Use Web's ordering of visible body
first and fallback summary second. Keep the user bubble for either or any
visible attachment or reference. When all are absent show the source
alone. Localize recognized complete fixed templates and preserve other
content. Ordinary chat references remain inline.

### Model changes

Show model changes as centered, read-only status rows within the transcript
column. Use a transparent background, minimum 24dp height, a decorative 16dp
`memory` icon, an 8dp gap and regular `bodySmall` (12/16sp) text. Both icon and
text use `OnSurfaceVariant`; no color exception applies. Keep the icon and text
group compact when it fits. Give the text `weight(1f, fill = false)` and center
its lines so long names wrap at 320dp width and 200% font scale without clipping.
Do not add divider lines, a surface, a click target or success Snackbar.

Use confirmed, delivered model annotations to compare consecutive distinct
Runs. Omit the first Run, follow-ups sharing a Run, rejected inputs and messages
still sending or queued without a claimed Run. Do not guess a model from the
composer for an unconfirmed message. If a historical Run has no recorded model,
do not infer a change across that unknown selection. Treat the built-in model
identifiers `auto` and `okou-1.0` as one selection and display it as `Okou`.
For other models, use the workspace catalog name or retain the model identifier
if its name is unavailable.
Reuse loaded names across chats. Opening chat options refreshes the catalog,
joining an in-flight read or retrying after a failed lookup.

| Confirmed change                          | Copy                                                            |
| ----------------------------------------- | --------------------------------------------------------------- |
| Different model                           | `Model changed to %1$s`, including its Fast or Ultrafast suffix |
| Same model, entering or leaving Ultrafast | `Speed changed to %1$s` with Ultrafast, Fast or Standard        |
| Same model, fast mode toggled             | `Fast mode on` / `Fast mode off`                                |

Place the row 20dp below the preceding turn's visible content and 12dp above
the new input's first element. A trigger source stays end-aligned 8dp above
its bubble, below the centered model notice.

While a task is queued or running and has a confirmed Run selection, compare
that immutable selection with the chat's current optimistic model settings.
Place `Next run will use %1$s` for a different model or Ultrafast tier, or
`Fast mode will be on` / `Fast mode will be off`, 8dp below the activity row.
Keep 24dp clearance after the notice to the composer. Use a polite live region
for this active notice. Update immediately on model selection, and hide it on
switch-back, rollback or task completion/stop/failure. Idle chats have no tail
notice. Keep the existing shared Snackbar for save failures.

Reasoning effort alone updates only the model panel and option subtitle: no
Run-level reasoning record exists for a transcript notice. Keep the composer
layout unchanged. Follow the bottom when already there; preserve the visible
message and its viewport offset while reading older content when either notice
appears, changes or disappears, including a pending input's confirmed delivery.

#### Model-change acceptance

- Verify first Run, same-Run steer, consecutive model/fast/Ultrafast changes,
  and an unannotated historical Run. Check a trigger source below the notice
  and above its original bubble.
- Compare consecutive Runs with `auto` and `okou-1.0` at the same speed.
  Verify that the alias change shows no notice. Switch from a specific model
  to the built-in model in standard mode and verify `Model changed to Okou`.
- Hold a model save during a live Run: the next-Run notice changes immediately.
  Switch back and reject the save separately; the notice disappears and a
  rejected save shows the shared failure Snackbar. Verify terminal hiding.
- Change reasoning effort alone and send while a model save is pending. Keep
  the panel's optimistic selection, but show a confirmed change only when the
  Run's recorded selection is known. Queued/unconfirmed inputs show no guess.
- Repeat notice insertion/removal at the bottom and while reading history.
  Inspect light/dark, 320dp, 200% fonts and TalkBack's single polite announcement.

## Structured feedback and inline references

In received and optimistically previewed user messages, keep adjacent plain text
and valid inline references (`chat_thread`, `project`, `artifact`, `template`,
`workspace_file`, `workspace_skill`)
in one continuous selectable `bodyLarge` (16/24sp) `OnSurface` text paragraph,
distinguishing inline reference titles with `Medium` weight. For chats,
projects, artifacts and templates, show the title without an added `@` or token fill.
The [composer](composer.md#at-sign-mention-suggestions) highlights `@Title`
while editing to mark the token's boundaries. Display titles that
look like URLs or Markdown literally. Keep inline references non-clickable with
no navigation target, and keep reference-only messages visible. Retain
`bodySmall` (12/16sp) `OnSurfaceVariant` supporting text for fallback
placeholders (unknown top-level parts such as `voice`, malformed parts, or
degraded incomplete-file/legacy references).

For workspace files and directories, show `@` followed by the full path.
For skills, show `/` followed by the name trimmed as in the public snapshot.
Treat a blank skill name as malformed. These prefixes are part of
the shared text. Keep surrounding text and spacing in order, wrap long paths
without ellipsis, and omit workspace IDs, skill paths, scopes and entry kinds.
Use the same read-only labels in notes, share selection and both previews.
Apply the public message limits in Unicode code points. A supplementary
character counts once in a file or skill path, a trimmed skill name, a
suggestion title or its rationale.

Render `feedback` parts as structured quote groups inside the user bubble,
grouping consecutive items that share the same source and forwarded-chat
context. Place a `bodySmall` (12/16sp) `OnSurfaceVariant` heading above each
group:

- `Suggestion` when the `feedback` part is immediately preceded by a valid
  `Okou suggestion context v1:` `additional_info` annotation;
- Otherwise `Forwarded from “<title>”` (or count variant) when the message has a
  forwarded chat source and the feedback source is not an artifact file;
- Otherwise `Quoted from <filename>` for an artifact source, `Quoted from an
email draft` / `Quoted from a sent email` for a mail source, or `Quoted from
your reply` (with plural count variants for multi-quote groups).

Render each quote inside a `2dp` `OutlineVariant` start-bordered container
(RTL-aware) with `12dp` start padding and selectable `bodyMedium` (14/20sp)
`OnSurfaceVariant` text, separating multiple items in a group with a `1dp`
`OutlineVariant` divider. When paired with a valid suggestion context, display
`titleSnapshot` (and `rationaleSnapshot` on the next line when non-blank) as
literal text. Without a valid suggestion context, show the original `quote`
with the same LaTeX delimiters and native formula layout as a reply. Leave the
rest of the quote as plain text. Render `feedback.note` below its quote
in original order using ordinary `bodyLarge` (16/24sp) `OnSurface` text and
inline references. Give unknown or malformed note items the same unsupported
placeholder as top-level content. Preserve the raw history archive.
During Find highlight, use `OnSecondaryContainer`
for headings, quotes, borders, and fallback text inside the highlighted bubble.

### Structured feedback and reference acceptance

- Read a For You `Write your own direction` message both while optimistically
  pending/queued and after history confirmation. Verify the `Suggestion`
  heading, `titleSnapshot`/`rationaleSnapshot` quote block, and user `note` in
  `bodyLarge` body text, and verify invalid or non-adjacent suggestion context
  falls back to verbatim `quote`.
- Read reply, artifact-file, mail draft/sent, forwarded-chat, and multi-quote
  feedback messages. Verify localized headings, dividers, quote-first order, and
  verbatim `feedback.note` text and inline references.
- Read a message with text, artifact references, and other inline references.
  Verify they flow inline in order with selectable, literal, non-clickable
  titles, and verify reference-only messages remain visible.
- Check URL-like and Markdown-like titles in chat and feedback. Verify that they
  appear literally, have no clickable target, and offer no action to open the
  artifact.
- Read a file, directory and skill alone, between text runs and inside quoted
  feedback. Verify the full `@path` and `/name` in order, even across line
  breaks. A malformed part leaves the adjacent text and a placeholder visible.
- End a 4,096-character file path, a 2,048-character skill path and a
  120-character skill name with an emoji. Check the labels at each limit
  and the placeholder one code point over. Repeat with a 120-character
  suggestion title and 200-character rationale. At the limit the shared
  quote shows both. Over the limit it shows the original quote.

## Reading and live history

Keep the last message ID and viewport offset for up to 200 recently used
chats per local account and workspace. Reopen a whole chat at that position,
otherwise at latest if absent, evicted, unavailable or on another device.
Clear a saved position on reaching the end, confirmed deletion or loss of
access. A direct message link, notification or
result takes priority and loads its target. Center a fitting target and
show a tall target at its start. On target failure explain the reason
and show the latest accessible result.

For direct navigation highlight the matched block for about two seconds
and move accessibility focus to it. Text uses the selected theme pair
and a 4dp shape with 2dp matching outer outline. Preserve original type,
leading and spacing. Image targets use the [image outline](#inline-images-and-video).
Clear the marker without moving the anchor.

Show matching local history immediately. If a background sync saved new
messages while the chat was away or reopening, show them even while the
foreground refresh is pending or offline. If saving a confirmed reply failed,
keep it visible while the saved history is behind. Show a newly restored
history even when its last message is unchanged.
After confirmed deletion or loss of access,
withhold the old history and reading position even if local removal fails.
Clear both as soon as the server acknowledges deletion, even while the list
is refreshing. If deletion returns 404 or the response is lost, wait for
the list to confirm the chat is gone. A deletion event from another client
or a later sync also clears the chat. A list snapshot can omit hidden chats,
so its omission alone does not establish deletion. A chat detail check during
send recovery or read status reconciliation can also confirm loss of access.
Clear the timeline and reading position on a current 403 or 404 from that
check. Keep both through temporary failures. When two checks of the same
chat details overlap, a newer success supersedes an older response, even
if one check is a retry or runs in the background. A detail check cannot
override a denial from the history endpoint. The same history access
rules apply when checking a stop or skip and when validating recovery
of a failed reply. A failure of the command itself or a subscription
check does not establish loss of chat access. After removal, sync the
entire history on the next visit.

A late background result cannot undo a newer access decision, even when
there are no new messages. During a background rebuild, order the snapshot
and each subsequent page by when that request starts. A later page can
confirm loss of access even if another refresh succeeded during the rebuild.
A pending local save cannot override a later denial. If a later background sync confirms
access and saves fresh history, show it on reopen even if the foreground
refresh fails. Keep the previous reading position cleared.
Open, foreground sync, explicit target load and older-page reads use the
current chat. Persist confirmed
events with it. First no-cache wait uses the common two-turn skeleton.
Recoverable read errors follow ongoing retry while the scope is needed.
Above the first loaded message request one earlier batch if available,
keeping the current message and viewport offset through the prepend.
The [shared history bar](../shared/state-and-feedback.md#refresh-priority)
appears below the app bar and reserves no transcript height. On confirmed
access loss, replace the transcript and any waiting header with the access
message, even if an accepted input is still waiting for history.

Follow new content when already at the end before it arrives. Keep the
anchor and focus while the user can scroll down, is selecting, or is
using a menu. Keep open summaries and in-place task presentation during
sync. On resume, resize or return from settings or preview, restore the
same reading state. Read changes from another device update list
indicators without moving the current viewport.

### Live transcript motion

At the end of a settled transcript, fade new sends, incoming replies,
triggered messages, activity and completion rows in over 150ms with
decelerating entry. Lift them 10dp into their final position. When an
activity header hands off to the first reply, apply the entrance to the
summary and content while keeping the Okou name and avatar fully visible.
Fade only the new body for a later reply in the same turn. Apply the
entrance to the first visible streaming chunk. Use direct list placement
throughout streaming so the reply and adjacent rows use the same layout
each time the text grows. A delayed suggestion for the same visible completion
fades in over 150ms.

When following the end outside streaming, give existing rows 200ms with
standard easing to make room for newly arriving rows. Use the final measured
geometry throughout for the reading anchor and automatic read. Short transcripts
keep their top alignment and use the entrance even when no row moves.
All durations and easing follow [shared motion](../shared/components.md#motion).

Apply transcript updates directly on cached and uncached opens, chat
switches, background resume, preview and settings return, target or
anchor restoration, history catch-up, and reconciliation of local or
streamed messages. Keep the viewport fixed when reading above the end
or dragging. Update directly at zero system animation scale, including
the reading jump, with the same focus and read behavior.

### Reading jump

Place at most one control 4dp above the message region's visible bottom,
centered normally and 12dp from the end in compact height. Use a 4dp top
inset on the composer. When there is more below, fade the last 24dp of
the transcript to the page background. Make the final message and
controls entirely visible at the end.

| Priority         | When                                                                | Target                                  |
| ---------------- | ------------------------------------------------------------------- | --------------------------------------- |
| `New reply`      | Newest reply unseen at a restored old position or after new arrival | Jump to latest and clear when displayed |
| `View progress`  | Active run and more than 80dp from end                              | Reveal current progress at the end      |
| `Back to latest` | Otherwise more than 80dp from end                                   | End of transcript                       |

Use a 48dp circle and centered 20dp `arrow_downward` for the icon-only
state. Label the control `Back to latest`. The labelled variant has at least
48dp height, 24dp corners, `labelMedium` (12/16sp, weight 500) text, a 16dp icon, 12dp horizontal
and 8dp vertical padding, and a 6dp icon gap. Use `SurfaceContainerLow`,
`OnSurface`, 1dp `Outline` and low elevation. Put it 8dp above any
Snackbar. Keep its axis and update the state in place. A tap directly
positions the target and moves focus. Sending from an old reading position
also returns directly to the end. During a settled visit, fade the control
in with decelerating entry and out with accelerating exit, both over 150ms.
During exit, withdraw its action and accessibility announcement immediately.

## Automatic read

When the chat is foregrounded and the currently known latest reply
actually becomes visible—including from cached history whose terminal
boundary already covers the chat's known unread timestamp—mark it read
locally and submit in the background without waiting for the per-open
history refresh to finish. Use a boundary at the latest actually displayed
reply. Apply the same rule on initial open, jump to latest, and following
live content. Preserve unread state while viewing skeleton, an old message,
stale cache, only suggestions below a hidden reply, or background content.

Project the read marker, Unread inclusion and Project count immediately
for the covered boundary. Preserve a later incoming reply that is still
unseen. Bind submission, retry, readback and receipts to the original
boundary. A manual mark unread takes precedence over older automatic
requests and snapshots and stops automatic reads for the current visit.
On the next visit, acknowledge displayed replies normally, even if the
chat reopened while the manual action was pending.

Keep temporary state in memory and use bounded safe retry. Terminal
failure or unknown result silently removes just that unconfirmed read,
using latest confirmed and newer user operations. Manual read toggles
use list feedback.

Verify by showing reply A, observing optimistic removal, then receiving
B while A's request is pending and B is offscreen. A's acknowledgement
and retry leave B in Unread and its Project count. Viewing B marks B
read. Repeat with a subsequent manual mark unread and with final
automatic-read failure.

Return to Inbox while A's acknowledgement is pending, mark the chat
unread and reopen it before the acknowledgement arrives. Verify that
the manual write follows A's acknowledgement and B stays unread until
displayed. If B was already displayed on the new visit while the write
was pending, acknowledge B once the write finishes.

## Run activity and turn summaries

Each manual message starts a visible turn on send, including a follow-up
to a running task. Keep the same bubble when a run claims it. An automation
trigger starts a turn when delivered. Keep each turn's most recent reply in the transcript
and attach activity, Stop, results and recovery to the
appropriate turn and task identity. Distinct earlier replies can expand
into a timeline. Count a streaming reply once and count only independent
earlier replies as steps. Deduplicate results within the same turn.

### Reply identity

Use a 48dp-minimum identity row. Place the 32 × 32dp Okou avatar with
10dp corners on the static light-blue diagonal brand texture, then
8dp gap and a 14/20sp name. Align the reply's left edge with the avatar
and leave 4dp below the identity row. In queued, processing and replying
states start the 8s brand daydream `AnimatedVectorDrawable` before the
first paragraph. Keep the same animation running as the first reply
replaces the waiting or working header. Keep crop, collar and background fixed. Use a normal
front-facing static vector for historical normal replies and completion.
Use front-facing crossed eyes for failure and a surprised
expression for stopped. At reduced motion use the matching static state.

When a run fails or stops before the first reply, keep that same
identity row and use the terminal avatar. Place the card or
`Task stopped` 8dp below. Body, summary, Copy reply, and Share reply appear
only for usable replies; View run logs (when `_debug` is enabled and the turn
has a run ID) and Credit usage can still appear. Historical terminal turns keep
their matching expression.

### Activity and Stop

Use `Waiting to start` below an accepted manual message when it is
waiting for a run. If the input status reports that a run claimed it before
conversation history catches up, keep the same Okou header and waiting row
until history can show the run's activity or outcome. When the run is active,
switch the activity in place. Use the same history snapshot for the
messages and activity so the header never disappears between waiting and
working. During an active run, show the running activity and
Stop below the latest steer while it awaits delivery. Keep the preceding
reply and work summary above the steer. If the run stops before claiming
it, keep the message in place and use `Waiting to start` until it is
claimed. Count work in a new run from the start of execution and use the
steer's send time as the boundary between turns within a run.

For an active visible chat, update the
current-task activity summary about every 15 seconds and fall back to
`Working…` or `Replying…` if unknown or unavailable. End activity polling
on departure and keep summaries scoped to the current task. Before the first
reply, place it below the Okou header (and any visible turn actions) after the
user message. After a reply or mid-run error, place it beneath the latest
content and any visible turn actions, keeping 8dp from preceding content
without visible actions or 0dp layout gap (`24dp` optical gap) after visible
turn actions. Keep the previous turn's summary above the new user message.

The activity row uses page background, a 16dp status slot, 8dp gaps
to content and a 48dp Stop slot. Use at least 48dp height when queued
or running, and 24dp when stopped. Text is one `bodySmall` (12/16sp, weight 400) line in `OnSurfaceVariant`, ellipsized with the full accessible string.
Center icon, status and action vertically. Use a supporting-color clock
for queue. For active work, use an opaque `Primary` four-petal Okou mark
(`okou_logomark` outer contour, 7.62dp outer radius inside the 16 × 16dp slot)
with a hollow tilted oval cutout (24.59° clockwise from vertical) running a
two-beat 1.6s cycle (800ms per beat): each beat rotates the outer contour 90°
clockwise using `e = 0.35 · easeInOutCubic(u) + 0.65 · easeInOutQuint(u)` for a
seamless 180° wrap while holding the inner minor semi-axis fixed at `0.320R`
and linearly contracting the major semi-axis from `0.475R` to a short-axis
pure circle (`0.320R`) at mid-beat (`e = 0.5`) and back to `0.475R` along the
same 24.59° axis without swapping orientation
(`0.320R + (0.475R - 0.320R) · |2e - 1|`). Maintain at least 3:1 contrast
against the page background. Pause animation outside the foreground and
viewport; reduced motion shows the static upright mark (`0°` rotation,
`0.475R × 0.320R` oval cutout at 24.59°) at full `Primary` opacity.

At the end of a full transcript, keep 24dp from the last visible activity,
stopped status, failure card border, reply action glyphs, or completion
footer to the input frame. Measure from the bottom of the visible artwork,
text, or outer border. The row can include some of that space below its visible
content. Keep the whole inline Stop target in the row.
Reserve the final clearance with the transcript's stable end item and keep
the reading position relative to its existing 16dp reference.

Use `stop_circle` at 20dp in a circular 48 × 48dp target with default
ripple. Tint the inline glyph with the active theme's `OnSurfaceVariant`,
matching the activity text and the
[Okou completion mark](#completion-and-follow-ups).
The accessible name is `Stop task`. Show Stop only in the activity row
and let it scroll and clip with the message. Retain the row and 48dp end slot
while a stop is being submitted. [Stop results](composer.md#queue-and-stop)
govern confirmed and failed transitions.

### Summary and timeline

| Visible replies this turn | Summary                                                                                                                                                     |
| ------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Zero                      | No row or reserved space. Use the relevant activity, pending or failure feedback.                                                                           |
| One                       | Static summary between header and reply. Use known duration, otherwise `Working` in progress or `Completed` after end.                                      |
| Two or more               | Expandable summary in place with latest reply still visible. Count each earlier independent reply as a step. Start collapsed and restore expansion by turn. |

When history confirms successful completion, discard unmatched streaming
previews for that run. Show the latest saved reply as the main response.
Continue to show partial text after a failure or stop.

Use known execution duration, otherwise elapsed since turn start.
Exclude pre-start queuing. At less than an hour round to seconds, otherwise round to minutes,
carrying into the next unit. Show up to two successive units at or below
hours, omitting trailing zero. For example, 59.5 seconds is one minute,
and 1h 59m 30s is two hours. In progress use `Working for 1 min · 1 step`.
After the turn ends use `Worked for 1 min 24 sec · 2 steps`. With only one reply,
omit step count, and with unknown duration use just the count when
present. Completion, stop, failure or the next delivered user message
ends the turn.

Use `schedule` for queued or superseded, `manufacturing` for replying,
`check_circle` for complete, `error` for failure, and `stop` for stopped.
Use `chat_bubble` for an unknown reply phase.
All phases use `OnSurfaceVariant`. Use 12/16sp statistics and 16dp
symbol 8dp apart. The static summary is at least 32dp high with 4dp
vertical padding. Leave 8dp before the reply when collapsed. Put the
trailing chevron next to the text, pointing end when closed and down
when open. Keep focus on it after toggling and announce statistics,
known phase, and expansion.

Use the [inline text action](#inline-text-actions) for expansion.
Show earlier replies in chronological order in 14/20sp supporting color,
with 16dp between replies and before the latest. The timeline starts
4dp below summary, with a 1dp `OutlineVariant` at 8dp from the text
baseline aligned to the phase symbol and 12dp to the older reply text.
Search can open only the matched turn. Keep the anchor at readback and
while a second reply turns a static row into an expandable one.

### Completion and follow-ups

Keep the reply header.

Center the finish row after the final reply and results. At default text
size, target 24dp from the last line's visible text, the last frame's
outer edge, or visible [reply action](#reply-actions) glyphs to the visible
finish group. Use a 16dp layout gap after text, 20dp after an outlined code,
table, image, or artifact frame, and 12dp after visible reply actions (`16dp`
from their `32dp` visual containers, `22dp` from their `20dp` glyphs). Text
leading can change the apparent gap at larger sizes. From start to end,
show a short line, the official 16dp
four-petal Okou mark, the normal completion event's local date and time,
and a second short line. Use 18dp × 1dp `OutlineVariant` lines, 9dp gaps,
and a minimum row height of 24dp. Render the decorative mark in
`OnSurfaceVariant`, matching the completion timestamp.
Vertically center all items in the row.

Use 12/16sp regular `OnSurfaceVariant` text, the app locale, device time
zone, and system hour cycle. Allow the timestamp to wrap within its slot
at narrow widths or large text sizes. Omit the timestamp when the
completion event has no time. Keep the work summary in its existing layout.

Show up to one suggestion for the latest eligible normally completed reply.
Fetch a suggestion when the cache has no matching result.
Request it once per eligible reply during a visit. Align the chip to the start
of the footer. Place its outline 24dp below the visible finish group for
both single-line and multiline labels. It scrolls with the transcript.
Use the standard outlined Material 3 `SuggestionChip` and
the Material Symbols Outlined `lightbulb`. Use the default `labelLarge`
style, icon size, and icon-to-label gap. Keep 8dp horizontal padding and add
4dp at the top and bottom inside the border for both single-line and
multiline labels (see [action geometry](../shared/components.md#tool-directory-and-actions)).
Keep the native touch target and 32dp minimum visible height. At default
text size, a single line stays at 32dp and two lines measure about 48dp.
Let the chip grow with the measured content at larger text sizes.
Ellipsize after two lines and expose the full suggestion to accessibility.

Keep 8dp of space between the bottom of the last visible footer element and
the end of the footer. Measure from the finish group when it stands alone
and from the chip outline when a suggestion appears. Count the chip's lower
touch-target inset toward that space. The transcript end item and composer
inset supply the remaining 16dp of visible clearance when the footer is at
the end of a full transcript. Verify the three visible gaps around the
finish group and chip at default scale.

On tap, append the full suggestion to the draft on a new line when needed,
or select an existing complete-line match. Preserve attachments, focus the
editor, and wait for an explicit Send.

Show the finish mark and any timestamp as soon as the reply normally
completes. Keep them while waiting for a suggestion and when the result is
empty or unavailable. At the end of the transcript, keep a late suggestion
visible as the footer grows. While reading above the end, preserve the visible
message and its viewport offset. Keep the draft, input focus, and expanded work
summary when the chip appears. Remove the footer on the next in-progress send,
waiting automation or new turn. Stop and failure use their own feedback.

Keep the latest usable result per chat in the current account and workspace's
[process-memory cache](../shared/state-and-feedback.md#data-patterns). On reentry,
include it in the first transcript layout when its user event is still the latest
eligible completed input, even after ten minutes. Empty and failed results can be
requested again on the next eligible visit. Evict the affected entry on confirmed
access loss.
Clear the cache when its workspace owner retires or the process exits.

Verify the finish row with and without a suggestion, including a failed request.
Verify single-line and two-line chip layout at default and large text sizes.
Verify a delayed suggestion at the end of a long transcript and while anchored
above it. Verify that tapping the chip fills and focuses the draft and that
tapping again selects the existing text.
Verify same-event reentry after more than ten minutes, a new completed turn,
reentry after an empty or failed result, and isolation across chats, accounts,
and workspaces and after access loss.
Verify the single-reply static summary and the expandable summary
at regular and narrow widths and at large text sizes.
Verify the order and centering of the finish row at regular and narrow
widths, including a missing time and the device's 12- and 24-hour formats.

## Inline text actions

Use for summary expansion, navigable trigger sources, and artifact source
conversation. At rest use transparent surface and `OnSurfaceVariant`
text and icon. Use a 12dp clip for native ripple and hover, and a 2dp
focus outline inset 3dp. Use 48 × 48dp minimum touch, 8dp horizontal
and 4dp vertical padding. Extend its outline 8dp towards the aligned
edge (start for start-aligned actions, end for end-aligned trigger
sources) to align the resting content with surrounding text or bubbles.
Use a 16dp icon and 8dp text gap. Fit the content including the
extension. Check text 4.5:1 and icon and focus 3:1.

## Failed replies and recovery

Place the failure card at the end of its turn, preserving content,
timeline, and artifacts. Give actions only to the latest still-recoverable
failure. Keep historical reasons readable. A turn with multiple signals
for the same failure shows one card. A recognizable legacy reason can
supply provisional content. Replace it with the structured terminal
result in place when available, using generic copy if that result lacks
a reason. Late legacy records leave the confirmed reason in place.
Retain separate cards for failures in separate delivered turns.

Use `Surface` at the same width as reply text, with 1dp decorative
`OutlineVariant`, 12dp corners, and 16dp horizontal and 12dp vertical
padding, anchored 8dp below identity, content, or artifacts. Use ordinary
card color for the run failure. Title uses 16/24sp `OnSurface` at weight 500.
Description starts 4dp below in 14/20sp `OnSurfaceVariant`. Display
account, usage, and balance 8dp below with `bodyMedium`, supporting labels,
primary values and tabular numbers. Use 8dp horizontal and 4dp vertical
label/value gaps. Apply the [shared read-only stacking rule](settings.md#settings-layout)
to the card width. Below 312dp or above 1.3 font scale, place each value
below its label with 4dp between label and value and 8dp between pairs.
Leave 8dp between content or state and actions, and 8dp
between wrapping controls. The primary action is a filled `Button`,
secondary an `OutlinedButton`, with defaults and at least 48 × 48dp touch
area. For the first read of recovery details, use the
[conversation action card skeleton](#conversation-action-cards) with the
`Loading recovery options…` accessibility label. Use supporting text for
verification and continuation in progress, and `Error` for confirmed
recovery-operation failure.

| Confirmed failure                                       | Explanation and available action                                                                                                            |
| ------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Execution timeout                                       | Time limit reached. Keep produced content and offer Continue.                                                                               |
| Reply length limit                                      | Reply reached the output limit before finishing. Continue.                                                                                  |
| Run storage full                                        | This run cannot save further files. Retry.                                                                                                  |
| Run out of memory                                       | Work was interrupted. Keep produced content and offer Retry.                                                                                |
| Codex temporarily unavailable                           | Explain temporary unavailability. Retry in the same chat.                                                                                   |
| Model rate limit or busy                                | Explain high requests or load. Retry or select an available replacement model.                                                              |
| Model response or startup timeout                       | Explain which wait expired. Retry or change model.                                                                                          |
| Provider temporary failure or request error             | Explain the confirmed provider condition. Retry or change model.                                                                            |
| Reply interrupted                                       | Explain the disconnect and keep generated content. Retry or change model.                                                                   |
| Selected model unavailable or restricted                | Select an eligible model. Expose Retry after saving an available replacement.                                                               |
| Usage limit on model account                            | Show affected account, known renewal time and eligible reset counts. Change model or, if confirmed eligible, Reset usage and continue.      |
| Provider account out of quota                           | Explain provider quota and open Model accounts.                                                                                             |
| Model account credential expired                        | Explain reconnection and open Model accounts.                                                                                               |
| Okou credits insufficient                               | Show known balance and open Credits.                                                                                                        |
| Claude terms required                                   | Offer `Open Claude` at the existing Claude destination. Follow the [external link rule](../shared/layout-and-navigation.md#external-links). |
| Conversation or context length limit                    | Explain limit and offer New Chat through the normal flow.                                                                                   |
| Oversized input or image                                | Explain shrinking the message or replacing the image.                                                                                       |
| Claude account verification required                    | Explain the required Anthropic verification.                                                                                                |
| Google account verification required                    | Ask the user to open Antigravity with the same Google account, complete verification and try again. No automatic retry or reconnect action. |
| Safety refusal                                          | Explain that the model declined the request. The ordinary editor remains available for a revised message.                                   |
| Internal authorization failure, absent or unknown cause | Use generic run-incomplete explanation.                                                                                                     |

Retry and Continue both send one continuation instruction in the same
chat through ordinary [send and queue](composer.md#send-and-queue). Keep
current draft, attachments and caret. Prevent repeated submission
until settled. Open Change Model in the current chat's shared model
panel, returning to the card. Disable recovery send while that choice
is saving. Roll back and show the model Snackbar on failure. Recovery
send is a separate user action. Linked Settings and new-chat actions preserve
the original draft and card on return.

Show `Reset usage and continue` only when the failure and account confirm
eligibility with a remaining use. The confirmation names the affected
account and consumption of one reset. Distinguish model usage, reset
allowance, and Okou credits. After an unknown result, `Check original reset`
continues verification or safely retries the same reset for the same
account. The original operation and its retries consume at most one reset
allowance in total. Retain the last confirmed count and `Unconfirmed`.
Use `Checking the original request…` while retrying. When attempts are
exhausted, explain the unconfirmed result and keep the same reset available
for verification. On confirmed reset, send one continuation only if the
turn is still eligible and there is no newer pending or queued message.
With a newer message, use `Usage reset. Sent messages will continue as usual.`
on the open card. Confirmed loss of eligibility preserves remaining actions.

For a confirmed usage-limit failure on a Google AI model, use the active
linked Google AI account and known exhausted-window renewal times, and handle
legacy output errors as subscription failures identically to ChatGPT and Claude.
Use the existing Continue action and keep paid usage reset limited to eligible
Codex accounts. For credential, reconnection, or provider-quota failures on the
latest turn, show `Open Model accounts` to open Model accounts directly and
return straight to the conversation card and preserved draft on Back. Refer
to Model accounts by its Android page name in credential and reconnection
descriptions. When returning to an active conversation whose latest failure
card displays server-backed recovery details, refresh those details in place
while keeping the displayed card and actions available during the read and on
transient failure.

## Reply actions

Keep the identity row for the avatar and Okou name. Show the turn action row
whenever at least one action is available for a display turn — including a
pending cold Credit usage slot — and omit the row when zero actions are
available or during Share conversation selection. Place available actions in a
transparent `FlowRow` at the end of the display turn: after the reply, artifact
cards, and any failure or stopped status when present; between the Okou header
and the active `Processing…` activity row before the first reply (keeping any
pending model-change preview notice below the activity row); or beneath a
standard completed Okou reply header on an ended textless `run.completed` turn
(latest or mid-history, single-turn, steered-final, or promptless) when at least
one action is visible, omitting both the synthesized Okou header and the action
row with zero extra space when no actions are visible or during Share
conversation selection. Non-ended bare user-only turns (consecutive same-run
textless steers, stopped-before-cancel prompts before cancellation arrives, and
live pre-reply prompts whose actions live on the activity row) omit turn
actions. Keep the live activity row, finish mark, and follow-up
below the actions. Present View run logs (only
when the active workspace enables `_debug` and the turn has a non-blank run
ID), Copy reply, Share reply, Fork from here, and Credit usage in that order.

Use Material 3 Extra Small `IconButton` controls for `monitoring`,
`content_copy`, `share`, and `fork_right` (`32 × 32dp` circular visual containers, `20dp`
glyphs, `OnSurfaceVariant` resting color) and an Extra Small `TextButton` with
`paid` and the total for Credit usage (`32dp` minimum visual height,
full-pill `ButtonDefaults.textShape`, `6dp` start, `10dp` end, and `6dp`
vertical content padding, `20dp` glyph, `4dp` icon-to-label gap, and
`bodySmall` tabular numbers in `OnSurfaceVariant`; see
[color exceptions](../shared/components.md#color-exceptions)). As an explicit
compact-toolbar exception to the shared `48dp` horizontal layout target,
disable `LocalMinimumInteractiveComponentSize` inside the action row so
adjacent `32dp` controls sit at a `32dp` horizontal pitch with `0dp`
horizontal gap (`12dp` between `20dp` icon bounds, matching Web and iOS reply
action bars) while preserving native ripple and focus clipping to each `32dp`
container and Compose's `48dp` vertical touch-target expansion. Align the
first visible glyph with the start of the reply text or card via a `6dp`
start outset. Leave a `4dp` layout gap above the action row after text or stopped status
(`8dp` after an outlined code, table, image, artifact, or failure frame; and
`0dp` directly below the `Okou` header—reusing the header's `4dp` bottom gap—on
pre-first-reply activity rows and ended textless completed turns, where the
synthesized header itself sits `20dp` below any preceding bubble or earlier
turn and `0dp` when first in the transcript) so icons stay clear of descenders,
links, and borders. Keep `24dp` visible clearance from the
action glyphs to a following live activity row (`0dp` layout gap plus the
activity row's `16dp` top inset and the button's `8dp` lower glyph inset), to
the completion mark, or, when no live activity row or completion footer follows,
to the composer frame (`12dp` end spacer plus the composer's `4dp` top inset and
the button's `8dp` lower glyph inset). Wrap the actions
with a `4dp` vertical row gap at constrained widths and font sizes. Android
selection owns text long press. Links, cards, tables and text selection have
independent interaction bounds.

Show View run logs only when `_debug` is confirmed enabled for the active
workspace and the display turn has a non-blank run ID, including in-progress
`Processing…`, streaming, steered, ended textless completed (latest or
mid-history, single-turn, steered-final, or promptless), failed, or stopped
turns (omitted on non-ended bare user-only rows such as consecutive same-run
textless steers and stopped-before-cancel prompts). Restore and refresh `_debug` through the shared workspace-scoped
[Developer options](settings.md#developer-options) state when a foreground
conversation is visible so cached debug visibility appears without layout jumps
and changes from Settings take effect immediately. Activating View run logs
opens `https://debug.okou.ai/runs/<encodedRunId>` using the
[external link rule](../shared/layout-and-navigation.md#external-links) and
reports browser launch failure in the conversation Snackbar.

Show Copy reply when there is copyable text, including during streaming. Copy
reads paragraphs, lists and table rows and columns in order. Insert an image
description and stable permitted link where the image occurred. A linked image
copies the outer destination. Copy the full rendered text. In the conversation,
starting Copy reply, Copy table or Copy code cancels any pending copy from
those actions. Keep the most recent choice on the clipboard. Android 13 and later
supply system feedback after a successful write. Earlier releases use
`Reply copied` once in a Snackbar. If the clipboard rejects the write, show
`Couldn’t copy reply.` in the conversation Snackbar on all supported releases.
This applies to replies with plain text and replies with code.

Show Share reply for a persisted, shareable assistant reply. Open the shared
Preview with the reply and its preceding shareable prompt, when one exists
for that turn. The preview uses a fixed selection. Closing it returns to the
same draft and reading position, and restores keyboard focus to Share reply.
Creation, uncertain write recovery, access and confirmed link actions follow
[Share conversation](#share-conversation).

### Fork from here

Show Fork from here on
the last persisted text answer of each display turn. While the composer
restores local drafts, hide Fork and keep other reply actions available.
Exclude streaming answers, errors and status-only turns. A follow-up during
a Run starts a separate turn. Keep the original output as the boundary even
if more messages arrive. Open the [fork composer](composer.md#reply-forks).

Show the verified source above the new chat's first message as
`Forked from <chat title>` with `fork_right`. Use
the existing trigger style and access rules. Open the exact output and
highlight it. Keep an unavailable source as a label. Ordinary forwarded
messages still link to the originating Run.

Verify the action order and wrapping in both themes and at 320dp with 200%
text. Check switching off, Share selection, multiple outputs, a stopped
turn with a reply, and Back from the event link.

### Credit usage

Show settled usage once per run, at its last eligible display turn, including
ended textless completed (latest or mid-history, single-turn, steered-final, or
promptless), failed, and stopped turns, while omitting intermediate bare
same-run steers. A steer can split a run into several display turns. Read visible ended runs in
batches of at most 100. Use settled usage for the total and breakdown,
including a confirmed zero.

Credit usage is optional. On a cold read, reserve a blank, non-interactive
slot without a skeleton. Use the button's `72dp` minimum width and match
its height, including icon, scaled text and padding. When the total arrives,
fade the icon and amount in together from 0% to 100% opacity over 150ms with
[decelerating entry](../shared/components.md#motion). Keep the other actions
in place. Show the result immediately when animations are disabled.

Show settled usage from the account and workspace's
[process-memory cache](../shared/state-and-feedback.md#data-patterns)
immediately. Keep it visible during refresh and update the amount in place.
Clear it when access is lost. If the result has no usage or the shared
bounded retries end without data, release the slot's width silently.
Keep the row height and other actions in place, including at large font
sizes. Remove the entire row if there are no other actions.

Open the shared [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
with the title Credit usage and a Total credits row. Use locale-formatted
tabular numbers. Group entries with the legacy ledger keys `auto` or
`okou-1.0`, or with preset keys matching `@preset/*`, under `Okou`. Use the
server name for recorded run models when available, identify generation models
by product name, and merge managed capabilities such as Data Search. Stack
label and value on narrow windows or at large font sizes using the
[shared read-only stacking rule](settings.md#settings-layout). Return keyboard
focus to the usage action when the panel closes.

### Reply action acceptance

- Copy a reply with a table and an authorized inline image. Share a persisted
  reply after a steer and verify Preview contains the corresponding prompt
  and reply. Dismiss Preview to the same draft and reading position.
- Before the first send is confirmed, copy a table from an incoming reply.
  Verify the clipboard contains only the table. Then copy the whole reply
  and verify it includes both the surrounding text and the table.
- Copy a plain-text reply, including in a provisional conversation. Verify
  the complete text, `Reply copied` on Android 12L and earlier, and system
  confirmation on Android 13 and later. If the write is rejected, verify the
  conversation shows the copy failure through its
  [shared Snackbar](../shared/state-and-feedback.md#snackbar-and-undo).
- For a run with multiple display turns, check that only the last has usage.
  Verify a textless failed run, a stopped run, zero credits, and an empty result.
  Hold a cold read beyond 250ms and verify the slot stays blank and has no
  action. Check the fade and stable row height when the amount arrives.
  At 320dp and 200% font scale, return an empty result, then a total on
  refresh. Verify that the row height and the positions of Copy and Share
  stay fixed and that Credit usage appears only with the total.
  For a failed turn with no other actions, return an empty result and then
  a total on refresh. Verify the row disappears and the credit action fades
  in when the total arrives.
  Reopen with cached usage and repeat with animations off. In both cases
  verify the total appears immediately.
- Leave a chat with one confirmed total and one empty result. Trigger a
  realtime resync in another chat. Verify the first chat refreshes only
  when its ended runs are visible again. Keep the confirmed total visible
  until the new totals arrive, then verify both amounts.
- View the details in phone, wide, and short layouts, in light and dark themes,
  and at 320dp and 200% font scale. Verify focus return and that Share conversation
  selection hides the reply actions.
- With `_debug` disabled, verify View run logs is hidden and reply action
  geometry is unchanged. With `_debug` enabled, verify View run logs appears at
  the start of the action row before Copy reply, Share reply, and Credit usage
  on in-progress `Processing…`, completed, streaming, steered, ended textless
  completed (under a standard Okou header), failed, or stopped turns with a run
  ID, is omitted on non-ended bare user-only turns (such as consecutive
  same-run textless steers) and when no run ID exists, opens
  `https://debug.okou.ai/runs/<encodedRunId>` via Custom Tabs,
  shows `Couldn’t open a browser.` in the conversation Snackbar if launching
  fails, hides during Share conversation selection, and disappears immediately
  after turning `_debug` off in Developer options or switching to a workspace
  without `_debug`.

## Share conversation

Open selection from More in a confirmed chat with shareable content. Keep the
chat in the same pane and start at its current reading position. Use the small
app bar with Close, the default `titleLarge` for Share conversation, and a
`TextButton` for Select all or Deselect all. Replace the composer with a bottom
action row showing the number selected and a filled Preview button. Preview is
disabled at zero.
Preserve the composer draft and the original reading anchor on exit.
Apply the [150ms crossfade](../shared/components.md#in-place-motion) to the
app bar and the bottom action area. The transcript changes mode in place
at its reading anchor. Only the current chrome owns input and focus.

Start with no selection. Users can independently select prompts and visible
replies. Use the default Material 3 `Checkbox` and make the whole message the
single accessible toggle target with a minimum height of 48dp. Apply
`SecondaryContainer` and `OnSecondaryContainer` to a selected row, with the
medium shape. Render selection content read-only so links and reply actions
cannot take over the row gesture. Keep the native transcript width and insets.
Select all covers the shareable history available when selection opens,
including content outside the viewport. It never includes later arrivals.

Eligible messages are persisted delivered prompts or automation inputs and
the visible persisted output reply in a display turn. Leave draft, sending,
queue, streaming, rejected, revoked, intermediate work and status events out.
A legacy completion-only reply cannot be added through the current server
contract. Preserve the remaining selection when an event becomes unavailable.

Preview, Link created, and Manage access follow the shared
[visibility scope and confirmed link](../shared/components.md#visibility-scope-and-confirmed-link)
contract used for [artifact sharing and access](artifacts-and-sharing.md#sharing-and-access).
As a confirmation flow, Share preview remains in the adaptive panel per
[preview container and viewport framing](artifacts-and-sharing.md#preview-container-and-viewport-framing).
Preview places Who can view first, followed by a concise snapshot summary
(selected messages, attachments, and linked artifacts; new messages are not
included) and the selected messages in their conversation order, with sender
and readable attachment labels. Default to Only me, which allows the snapshot
owner to open the link. Workspace members refers to the source workspace.
Anyone with the link allows viewing without signing in. Create link publishes
only the selected content. Future messages never join it.

In Share conversation and Share reply, keep workspace paths and skill names
literal in prompts and feedback notes (workspace files are not uploaded), and
copy eligible attachments and linked artifact files while keeping other links
as links. A link inside a workspace label or formed by joining the label to
adjacent text does not trigger the incomplete-preview warning.

The snapshot encloses chat, project, artifact and template titles in brackets
and can rewrite links inside them. Keep native titles unadorned and check
each title separately. Warn when a title contains a possible managed file
link. For absolute links, check the normalized path and host. An R2 storage
host warrants a warning with or without an explicit port, including port
zero. An ordinary URL with an artifact path only in a query parameter
needs no warning.
In a title, recognize HTTP and HTTPS in any ASCII letter case. Keep paired
parentheses, brackets and apostrophes inside external URLs. An artifact
path in such a URL does not warrant a warning. A separate managed link
still does, even when its Markdown label immediately follows the URL.
When deciding whether a bracketed label has a Markdown destination, use
the publisher's Unicode case folding for the scheme. This check determines
where the preceding URL ends. It does not expand which schemes start a URL.
For links starting inside the title, include the closing bracket and
adjacent prose when deciding where the link ends. The publisher removes
file parts before this check. A link starting in the prose alone does not
overlap the title.

Check whole Unicode code points after an unmatched `)` or `]`, keeping
supplementary letters and digits inside the URL.

The publisher may recognize a letter or digit that the device's Unicode
version does not yet classify. Check whether continuing the URL through
that character would also identify a managed file. A new symbol can end
one URL while a new letter continues the next, so also check the separate
URLs recognized by the device. If only one interpretation identifies a
possible file, the preview can give an extra warning. An unknown character
alone does not warrant a warning.

Keep internal context, run provenance and source identifiers out of the
preview. Use the public quote content without private source labels. Check
suggestion context adjacency after excluding files and run references, as
the public text projection does. Transcript adjacency stays unchanged.

In selection and both previews, label an annotated image with the filename
of the shared PNG. Replace the last extension with `.annotated.png`, or
append it if there is no extension. Leave the original chat attachment
unchanged. When the same file occurs more than once, Preview uses its first
selected filename in event order for all copies.

In selection and both previews, let the full trigger message wrap, including
event subjects. Keep the compact single line in the transcript. When a
workflow message has only attachments, show the summary the link includes
above the filenames. This is the trigger brief when available, otherwise
the workflow name. Keep the workflow name out of messages with public text.

If a selected message or note has content Android cannot preview, retain its
placeholder and show `The link may include content you can’t preview.` in the
existing polite `bodyMedium` / `OnSurfaceVariant` status above Create link.
Keep write feedback higher priority. The warning follows the selected messages
and does not change eligibility or require another confirmation.

Show progress at Create link. If the outcome is uncertain, keep the original
selection and audience fixed. Create link checks the original ID and reuses the
same request if eligible under the [shared write rules](../shared/state-and-feedback.md).
Keep the preview, selection, and audience on recoverable failures. If the
selection is too large, let Back return to edit it. Present the confirmed link
and its scope, with Copy link and Manage access. For a link that others can
view, Share link opens the Android chooser with the confirmed address.
If Android rejects Copy link, show `Couldn’t copy link.` in the Link created
panel and keep the confirmed address available for retry. Successful copying
clears the prior error. Show `Link copied` on Android 12L and earlier and let
Android 13 and later show the system clipboard confirmation.
Scope edits retain the same link and take effect in the UI after server
confirmation. A failed scope save keeps the draft and restores Save. When
a response is lost, show `Couldn’t confirm access.` in the supporting color.
Label the scope `Last confirmed access` even after Back.
Keep Manage access available. Withhold link handoff until the scope is
confirmed. Save checks the same link before writing. If the link becomes
unavailable, clear its actions and keep the original chat accessible.
Completed links also appear in Chat resources.
Closing the preview before creation returns to selection. Closing an unconfirmed
operation, the link result, or Manage access returns to the original chat.

Preview updates in place to Link created, with an anchored height change.
Manage access opens as a child of Link created, and Back returns to Link
created with the [shared compact panel transition](../shared/components.md#motion).

### Share acceptance

- Use fixtures to compare selection, Preview and Share reply with the public
  projection. Check a reference-only prompt and a mixed prompt with a long
  directory path, skill, quoted note, attachment, linked artifact and ordinary
  URL. Verify the snapshot summary, literal labels and Only me default. At
  320dp and 200% text in light and dark, check wrapping and scroll access,
  one accessible checkbox per message and no nested link actions.
- Share a trigger with a long email subject. Check that its final words wrap
  into view and the private source title stays hidden. With an attachment
  and no public body or brief, check that the shared workflow name appears
  above the filename.
- Compare an annotated image with its chat attachment. Check the shared PNG
  name, including a multi-dot filename, without displaying the original ID,
  annotation data or a download action. Select two events with different
  names for one file, then deselect the earlier event and check the name.
- In both previews, check `@Reports/artifacts/ab12cd34ef.pdf` as a workspace
  path and as the directory mention `@Reports/artifacts` followed by the text
  `/ab12cd34ef.pdf`. Verify the literal text without a warning in a prompt
  and in a quoted note. Insert an attachment between the prompt parts and
  check that its filename and the snapshot summary remain visible.
- Put a skill immediately after an uploaded file URL ending in `#`. Check
  that `/review` remains visible without a warning, including in a quoted
  note. Include a separate artifact link and verify the snapshot summary.
- Place a project named `Reports/artifacts/ab12cd34ef.pdf` next to a workspace
  label. Check for a warning in both the prompt and a quoted note. Repeat
  with an upload URL containing `/./` and an R2 URL with no port, `:443`
  or `:0`. An unrelated host with port zero, an ordinary title URL ending
  in `?next=/artifacts/info#` or a project named `Reports/artifacts` followed
  by a skill must stay clear.
- In a prompt and a feedback note, use a project title containing an
  upload URL starting with `HTTPS://`. Verify the warning appears.
  Replace it with `https://example.org/docs(v2)/artifacts/ab12cd34ef.pdf`
  or `HTTPS://example.org/browse?next=/artifacts/info#` and verify the
  warning clears. Append `[report](/artifacts/ab12cd34ef.pdf)` to the
  external URL and verify the warning returns.
- In `https://example.org/docs[report](httpſ://example.org)v1/artifacts/ab12cd34ef.pdf`,
  the long s (U+017F) counts as an s for the Markdown boundary. Verify
  that the separate artifact path warns. Replace the destination with
  `v2` and verify the whole path stays in the external URL.
- Follow a project named `https://app.okou.ai/docs` immediately with
  `/../artifacts/ab12cd34ef.pdf`. The published URL includes `docs]/../`
  and resolves to an artifact. Check for the warning, including with an
  intervening attachment. Insert a space before the suffix and verify
  the warning clears.
- In a prompt and a feedback note, check unmatched `)` and `]` followed by
  supplementary letters and digits (`𠀀`, `𝟚`). Verify that
  `https://example.org/docs)𠀀/artifacts/ab12cd34ef.pdf` and
  `https://example.org/docs]𝟚/artifacts/ab12cd34ef.pdf` stay clear,
  normalized uploads such as
  `https://api.okou.ai/docs)𠀀/../api/web/file-url?file_id=<id>` and
  `https://api.okou.ai/docs]𝟚/../api/web/file-url?file_id=<id>` warn, and a
  separate managed Markdown link immediately after the external URL still warns.
- On a device with older Unicode data, repeat the upload check with
  `docs)Ᲊ/../` (U+1C89). Verify that the warning appears and that
  `https://example.org/docs)Ᲊ/info` stays clear. Repeat both checks with
  `https://example.org/)␧` (U+2427) immediately before the URL.
- With an attachment between a suggestion and its quote, compare the
  preview to the shared suggestion title, rationale and note.
- Select a prompt with an unknown note or malformed reference next to readable
  text. Verify the warning before creation in both previews. Deselect it and
  verify the warning clears. Check that internal context alone adds neither
  a warning nor a placeholder and that raw JSON and private metadata stay hidden.
- In a forked chat, verify the source opens the original reply from the
  transcript. Selection and both previews show the workspace labels without
  the source title or link. An invalid fork target keeps its unsupported
  placeholder and the incomplete-preview warning.
- Open Share conversation from an existing chat while scrolled away from its
  end. Select a prompt and reply independently and verify Select all reaches
  older rows without including a live reply or queued content.
- Close selection during its crossfade and verify the original reading anchor,
  draft and Chat actions focus. At zero animation scale verify the same
  restoration immediately.
- Start selection while a draft image or file preview is still opening.
  Close selection during the crossfade. Verify the draft stays intact
  and no preview opens until the next tap. Repeat with an uploaded file
  that has no local copy.
- Tap a notification for the open chat while selection or the Share reply
  preview is active. Verify that sharing closes, the target run comes into
  view, and keyboard focus stays with the destination. Verify that a
  cross-chat notification or a system share also closes sharing and opens
  its destination. If the user opens Share reply during a notification
  lookup, the preview stays open when the lookup finishes.
- Review the actual selection and the three inline descriptions, including
  the source workspace name. Verify that Only me is initially selected and
  receives keyboard focus. Go Back to edit without losing the selection or
  draft. Compare Preview, Link created, and Manage access in light and dark,
  including at 320dp and 200% font scale. Verify that the options, transcript,
  URL and actions remain reachable. With Create link focused, scroll through
  a long preview and back and verify that focus stays on Create link. Cover
  short and wide windows as well.
- Create one link and verify its confirmed scope and the in-place height
  change. Open Manage access and go Back. Verify the compact push and pop
  and that input and focus belong to the active level. Repeat at zero
  animation scale. Copy the link, open the native chooser, and change access
  on the same link. Finish and recover the original reading anchor and focus.
- Reject a clipboard write in Link created. Verify the inline error keeps the
  address and action positions stable. Retry and verify the error clears on
  both Android 12L and Android 13 or later.
- Lose the response to an applied scope edit. Change the selection and go
  Back. Verify the old audience is labeled as last confirmed and Copy and
  Share are unavailable. Reopen Manage access and confirm the applied scope
  without a duplicate write.
- Open Manage access, remove the link from another client, and try to save.
  Show that the link is unavailable and return to the original chat and draft.
- Hold creation pending, then lose its response. Verify that the selection
  and audience remain fixed and Create link checks the original share ID before
  any safe resend. Compare action bounds across Create link, Creating link…
  and Checking…, and across Save and Saving…. Verify that a size rejection
  stays visible when changing the audience, Back returns to the selection,
  and access loss retires the share visit.

## Links and cards

Use underlined main-color `bodyLarge` (16/24sp) inline link text, a 2dp focus
outline, and native text link interaction. Recognize both Markdown links
(`[label](url)`, `<url>`) and bare `http(s)://` URLs or trusted platform
relative paths (`/chats/`, `/artifacts/`, `/f/`, `/api/web/file-url?`,
`/connectors/`, `/mail/drafts/`, `/subscriptions/`, `/browser/actions/`,
`/browser/authorize/`, `/browsers/`, `/banking/access`, `/elicitation/`, `/computer-use/`,
`/agents/`,
`/?settings=billing&billingView=`) outside fenced code blocks,
indented code blocks, and inline code spans. In Markdown tables, keep bare
artifact links and valid action links inline. Show an invalid action's URL or
custom label as plain text in its cell. If the action wraps an image, tapping the
image opens its own preview. Keep URLs inside quoted HTML attributes literal
across line breaks in a paragraph. Links in surrounding prose stay clickable
after code spans or escaped HTML examples. Match trusted
platform origins across the configured web and API origins (including `app`,
`api`, `platform`, and `www` host variants), `app.okou.ai`, and preview
`.vm6.ai`/`.vm7.ai` service hosts. Respect CJK and Unicode typographic
delimiters (such as `链接：https://…`) while keeping URLs embedded in
identifiers, paths, or query syntax literal, and trim trailing prose
punctuation without stripping Link Wallet `_` signature characters.

Identify bare URLs during inline Markdown parsing. Preserve URL characters such
as `*`, `_`, and `~` in paths, queries, and fragments. Use a space or an explicit
Markdown link to separate a bare URL from adjacent prose emphasis. CommonMark
can apply matched emphasis around the link. Validate action destinations
consistently across prose and tables.

While an assistant reply is actively streaming, hold a bare URL at the stream
tail as plain text until terminating whitespace (including Unicode spaces), an
unmatched closing wrapper such as `)`, `）`, `]`, `}`, `>`, `】`, or `」`, a closing
table pipe, or prose punctuation followed by whitespace arrives. Closed
Markdown links and closed emphasis wrappers can promote immediately. A
complete supported inline HTML tag directly after a bare URL also ends it.
Inside a closed `<time>` wrapper, a bare URL in the visible fallback label
can promote immediately. Always re-evaluate a persisted replacement even when
its text is unchanged so a final bare URL promotes without requiring a trailing
boundary. Apply this rule to each reply's own stream state, including cards
collected from earlier replies in a collapsed turn. Separate adjacent wrapped
URLs and keep paired brackets inside a URL, including parentheses in paths and
square brackets in IPv6 hosts.

Chat and message links are transparent with `OnSurface` and a 16dp icon 4dp
from the label. Allow natural wrap. Open the chat or message target and restore
original draft, anchor and focus on return. Uppercase and lowercase chat UUIDs
open the same conversation. Explain unavailable targets in the source.
Keep remote-device approval links with or without a trailing slash after the
chat UUID out of plain chat-jump routing so they preserve their query parameters.
Recognize Plan Upgrade links from trusted platform origins.

External URLs and valid trusted platform action URLs without an interactive
native card follow the [external link rule](../shared/layout-and-navigation.md#external-links).
During a new chat's first-send confirmation, render links as plain text
when the conversation cannot open their destinations yet. Links with a
working native Mail review or independent preview action remain available.
If an inline image has an unavailable outer link, its authorized image opens
in the inline media gallery.

Outside tables, render malformed, retired (`/connectors/accounts/<id>/select`),
cross-chat (`threadId` mismatch), or cross-member (`orgId`/`userId` mismatch)
recognized action URLs as a read-only `Action unavailable` card using the shared 12dp
failure-card container (`Surface`, 1dp `OutlineVariant`, 16dp horizontal and
12dp vertical padding, `titleMedium` title and `bodyMedium` `OnSurfaceVariant`
description). Preserve surrounding prose when a card link shares a line, omit
empty standalone outer wrapper decorations (`(…)`, `（…）`, `<…>`, `**…**`, or a
standalone card-only quote border), use 12dp spacing between text and cards and 8dp between
adjacent cards, and keep collapsed earlier replies compact.

Artifacts, hosted pages and templates use their name, type and available
thumbnail. Keep cards in message order and open the
[appropriate preview](artifacts-and-sharing.md#artifact-previews), including
when a previewable artifact link stays inline inside a table or after an
earlier occurrence in the same reply. Keep image artifact cards from table
cells available when an earlier reply collapses. If the latest reply already
shows the same artifact in a table, omit the duplicate card from earlier replies.
Use a type icon with missing art. Play media on user action. Recovery cards use
their own controls and 8dp spacing. Keep cached details available within access
scope.

### Conversation resource cards

Artifact, mail draft and Cloud Browser preview cards use a `Surface` with
16dp corners, a 1dp `OutlineVariant` border, and zero elevation. Fill the
reply width, with a 480dp maximum for cards containing a screenshot or diagram
frame, consistent with [Mermaid previews](#code-and-diagrams). Actionable cards
use one native clickable target with ripple and the shared 2dp keyboard focus
outline.

The header is at least 60dp high with 12dp horizontal padding, 8dp vertical
padding, and 8dp gaps between elements. Use a 20dp leading symbol or a
32 × 32dp thumbnail with 8dp corners on `SurfaceContainerHigh`. Use a wrapping
`bodyMedium` SemiBold (600) title with a 2dp gap to wrapping `bodySmall`
supporting text. Use a 24dp `chevron_right` for in-app navigation or a 20dp
`open_in_new` for browser handoff, both tinted `OnSurfaceVariant`.

Follow the [shared color roles](../shared/components.md#theme-and-color).
Use `OnSurfaceVariant` for supporting text, stopped states and temporary
read failures, `Primary` for live status, and `Error` for actionable account
or authorization problems and confirmed email delivery failure (`Bounced`).
Describe the status in text.

When cached history opens while workspace access is being checked, keep
valid standalone Mail links and Browser Session previews in their resource
card slots. Use the delayed static skeleton without an open action until
the workspace can supply card state. The normal batch availability rule
applies once the Mail owner attaches.

### Conversation action cards

Use the shared `ConversationActionCard` container (which
[failure feedback cards](#failed-replies-and-recovery) also wrap via
`FailureFeedbackCard`) for inline action cards. Use `Surface`, a 1dp
`OutlineVariant` border, 12dp corners, and 16dp horizontal and 12dp vertical
padding. Use `titleMedium` for the title and wrapping `bodyMedium` for
descriptions and status. Follow the [shared color roles](../shared/components.md#theme-and-color)
and [write reconciliation rules](../shared/state-and-feedback.md#write-results-and-reconciliation).
An action-card follow-up belongs to one request in one chat. Use its issued
IDs when available. For banking, built-in connections and permissions, Web
and Android share the same IDs for the same link in the same assistant event.
A later event with identical text starts a separate request.

Open one card sheet or confirmation at a time, even for repeated links.
Keep the review and its live status available when the source scrolls out of
view. On keyboard dismissal, return focus to the initiating action when it
is still available. Leaving the chat closes its overlays and clears unsent
form input. A submitted action or protected verification can still finish.

Check the original input receipt before sending and after an uncertain write.
Show `Follow-up sent` for queued or accepted inputs. Show `Follow-up rejected`
or `Follow-up revoked` for those recorded outcomes. Neither can be resubmitted.
If the chat later records a rejection or revocation of a queued input,
replace the sent label on that request, including in its open review sheet.
Match the persisted replacement to the original input in the same chat.
Keep the confirmed access state and ignore optimistic messages.
A recorded outcome also settles an uncertain send, even if the status check
is temporarily unavailable. Replace the pending message and remove follow-up
controls on the card and in any open sheet. Keep separate access management
available. If the receipt arrives while checking
the device list, skip both the access grant and the follow-up.
If the receipt arrives while a permission batch is being applied, keep the
acknowledged changes and skip any remaining writes for that request.
A definitive refusal of the send itself also shows `Follow-up rejected`.
Keep the confirmed grant and stop automatic sends. If another client later
records that same input, show its persisted status without repeating the
grant or the send. An older queued input cannot override a recorded
rejection or revocation. Apply the same decision to the card, the retained
action state and the chat refresh after a successful send. A receipt
arriving during a prerequisite check or a send takes precedence over that
attempt's result. Keep that receipt even if the user switches chats before
the response arrives. A receipt during retry backoff ends the wait. A queued
input can be displayed immediately while an in-flight status read finishes.
Keep its final rejection or revocation if the read returns one.
If a workspace credential expired, check the
receipt with an authorized read and resend at most once when missing and
still allowed. Keep transient failures on the existing backoff and recheck
prerequisites before retrying.
Use `OnSurfaceVariant` for descriptions, temporary read failures, pending or
unconfirmed outcomes, and expired or stale requests. Use `Error` for confirmed
write failures or rejections and for actionable account or authorization errors.
Describe the status in text and announce changes politely.

Leave 8dp before the inline action row and 8dp between controls on both axes.
Place the filled Material 3 `Button` first and the secondary `OutlinedButton`
(for example, `Cancel`) after it in reading order. A sole primary action is
filled. Retain the native 48dp minimum touch targets and allow labels and
controls to wrap.

Use the shared adaptive [panel and form
actions](../shared/components.md#menus-panels-and-confirmation-dialogs) for a
standalone review such as connector permission approval. End-align the footer
with `Cancel` first and the primary confirmation last, using 8dp horizontal
and vertical gaps even when the controls wrap onto separate rows.

For a first read without usable data, reserve the content slot and apply the
[shared skeleton geometry](../shared/state-and-feedback.md#skeleton-and-progress-geometry)
and [250ms delay](../shared/state-and-feedback.md#content-reads). Use a static
`ChatSkeletonBlock` with a localized accessibility label for the pending read.
The slot stays blank until the delay elapses. The block stays static at every
animation scale. Keep usable details visible while refreshing.

While workspace access is being checked for cached history, use the same
outlined container with a reserved skeleton slot for valid cards that
need workspace data. Keep their actions unavailable until the workspace
can supply card state. Invalid links still show Action unavailable.

When Android cannot open an external action URL, use the originating
conversation's [Snackbar](../shared/state-and-feedback.md#snackbar-and-undo)
with `Couldn’t open a browser.`. Keep the card's status visible.

### Cloud Browser session preview

Promote a trusted `/browsers/<chat-id>` link for the current conversation to
a native resource card, including bare and Markdown links. Keep malformed and
other-chat browser links as ordinary links. Table links remain in the table.

Use the [conversation resource card](#conversation-resource-cards) with its
media width cap, a leading `language` symbol, and an `open_in_new` trailing
symbol. Use `Primary` for `Live`, `Error` for `Authorization required`, and
`OnSurfaceVariant` for `Stopped` and `Couldn’t load browser details.`.

Reserve a 16:10 `SurfaceContainerHigh` screenshot frame below the header in
every state. While the first summary is pending, use the shared 250ms delayed
static skeleton in the header. Show the confirmed browser name and screenshot
when available. Active is `Live`; suspended or an absent session is `Stopped`.
Show authorization-required distinctly. A missing or failed screenshot leaves
the frame as a placeholder and never changes the session status. Fade a newly
loaded image in over 150ms using the shared deceleration, directly at reduced
motion. Do not animate the frame's size.

Refresh mounted cards on foreground return, browser-session changes for this
chat and realtime resynchronization. Retain known content while refreshing or
after a failed refresh. Reads use the shared bounded retry policy; a failed
first read shows `Couldn’t load browser details.` without a retry control. No
card read acquires a viewer, extends a browser lease or resumes a run.

Activating the card opens its original trusted link in Custom Tabs, even when
the session is stopped or requires authorization. Preserve keyboard focus
across the browser handoff. If Android cannot open it, show the conversation's
`Couldn’t open a browser.` Snackbar.

Verify Live with and without a screenshot, Stopped, Authorization required,
and failed first reads. Check that each status uses the specified color.
Exercise refresh during an in-flight read, duplicate mounted links, foreground
return, a different chat's realtime event, and workspace owner replacement.
Capture light and dark themes, 320dp at 200% font scale, and a short window.
In a wide reply column, verify the 480dp cap. Header text wraps while the
screenshot keeps its ratio. Keyboard activation and reduced motion preserve
the same content and target.

### Mail draft review

Promote a trusted single-draft or enabled mail-batch link in its own top-level
paragraph to a full-width resource card. Keep links in prose, lists, quotes and
tables in place and open the same native review on activation. Load a stored
batch's title, ordered membership, providers, and statuses together. Use an
ordinary link when batch review is disabled or the batch cannot be found or
accessed. While the batch capability is unknown, show the shared card
skeleton for a standalone link and wait for the capability read before
routing an activated inline batch link. If the read fails, show a load
failure and check again on renewed review or foreground demand. A batch
card with a failed capability read retries when tapped. A batch already
confirmed unavailable opens its ordinary link on later activations without
another batch read while the confirmed result is retained.
Find searches the text visible in the transcript, including inline mail links,
and omits standalone mail action URLs (consistent with other standalone action
blocks).

Use the [conversation resource card](#conversation-resource-cards) with a
mail symbol or provider mark and the draft subject or batch title. Show
recipients and status for a single draft, or the email count and sent progress
for a batch. Show `Queued` when all batch members are queued and a localized
queued count when only some are queued. Use `OnSurfaceVariant` for the
progress and allow the labels to wrap. Use the shared static skeleton for
unknown details after the first-read delay. Keep known information during a
refresh. A deleted or unavailable single card stays visible without an open
action or trailing chevron. Summarize To recipients, or Cc and Bcc when To
is empty.

When bounce status is enabled, show `Bounced` when delivery failed for at
least one recipient of a sent email. Use the Material 3 `Error` color for
`Bounced` on a single-email card, in its detail panel, and on the affected
batch row. A one-email batch whose member bounced shows its email count and
`Bounced` in place of sent progress. Its batch panel shows the status on
the row only. For multiple emails, show the affected email count (e.g.
`2 bounced`) in `Error` after sent and queued progress on both the card and
the batch panel. Wrap as needed. Count each affected email once, including
it in the sent total. Omit zero bounce counts. If mail changes before the
first summary loads, use the returned list to check which changes affect
this batch. Refresh the summary once for matching changes without loading
individual emails for the card. When opened from a bounced batch row, show
`Bounced` while the email details load. If the first detail response lacks
the failure already reported by the batch, keep that status and refresh
the affected email once.
Keep sent email details read-only and offer the provider link when available.
If the first bounce status check fails, keep sent email review available.
Check again when review opens, even if the card is still visible. Show
failures only once bounce display is confirmed enabled. Keep that
confirmation during a pause while mail remains on screen. After leaving
all mail views, wait for a fresh confirmation before showing bounce
statuses, counts or addresses on a new visit.

In single and batch member review, list the reported addresses and their
localized reasons below the recipient fields. Use wrapping `bodyMedium`
text in `Error`, with 4dp between entries. Keep the original recipients
neutral. Do not infer delivery to anyone else. With only a batch status,
wait for reported details before naming an address or giving a reason.
Show up to three failures in full. For longer lists, show the first two
and a Material 3 text button with the remaining count. If the complete,
nonempty To, Cc and Bcc address set matches the failures ignoring case,
replace that preview with `All 4 recipients bounced` (using the actual
count), a shared reason only when identical, and `Show addresses`.
Expand in place and offer `Show less` to collapse the list.

Open native review in the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
(as an action-confirmation flow per
[preview container and viewport framing](artifacts-and-sharing.md#preview-container-and-viewport-framing)).
A batch lists the unique drafts in stored order, with sent progress, the same
queued summary as the card, and individual statuses. Offer wrapping Material 3
`FilterChip` filters (`All`, `Drafts`, `Sent`) with full-batch counts. Bounced
sent emails remain visible under `All` and `Sent`. Paginate the filtered list
in pages of up to 20 rows with `Previous` and `Next` controls, loading draft
details for the current page plus any currently selected drafts so selection
persists across page turns and filter changes without eagerly loading
unselected pages. Show `No drafts left` when `Drafts` is empty because every
member is already sent or deleted, and `No matching emails` for other empty
filtered views. Keep unavailable batch members in their original positions as
readable rows under `All`.

Allow selecting idle ready drafts (status `Draft`, details available, no
reconnection required, no unconfirmed write, and at least one recipient) via an
independent leading Material 3 checkbox on each eligible row, keeping the row
itself clickable to open draft detail. Omit the checkbox on `Sent`, `Deleted`,
and `Unavailable` rows; disable it on loading, queued, sending, reconnect,
no-recipient, or unconfirmed rows, and while a bulk action is in progress. When
`Drafts` has at least one member and the active filter is not `Sent`, show a
`Select all ready` row with a Material 3 `TriStateCheckbox` and selected count
that toggles all loaded ready drafts in the active filter. Automatically drop
drafts from selection if they become sent, queued, sending, deleted,
unavailable, unconfirmed, reconnect-required, or recipientless.

Show a pinned batch footer whenever the batch still has drafts, an active bulk
action, a bulk outcome notice, or a failed capability check. Present a
destructive `Discard` text button before a filled `Send` / `Send N` button,
enabled only when at least one ready draft is selected and idle. Confirm bulk
Send in `OkouConfirmationDialog` with recipient/subject preview (up to three
emails plus the remaining count and `Each email will be sent separately.` for
multiple drafts). On confirmation, re-verify `mailBatchSend` before submitting
`POST /api/mail/drafts/send`: close without sending if disabled, surface a
temporary notice if the check fails, or run non-blocking bulk Send and announce
partial outcomes (`sent`, `queued`, `already deleted`, `failed`, `couldn’t be
confirmed`, `not sent`, `skipped`, and rate-limit guidance) in a polite live
region. Keep failed, rate-limited, and not-started drafts selected for retry
while deselecting sent, queued, deleted, unconfirmed, and skipped items. Do not
issue reload storms on `queued` or `rate_limited` outcomes. Confirm bulk
Discard in a destructive `OkouConfirmationDialog` noting that sent emails are
unaffected, then delete selected drafts sequentially via
`DELETE /api/mail/drafts/:mailDraftId` with live progress, preserving Outlook
post-delete readback and stopping early on provider rate limits or auth/session
failures. Show concise per-row batch outcomes (`Failed` in `Error`, `Outcome
unknown`, `Rate limited`, and `No recipients` in `OnSurfaceVariant`).

Use a 72dp minimum height, 12dp corners, Material 3 list padding and 12dp
element spacing for two-line batch and attachment rows. Use `bodyLarge`
titles and `bodyMedium` supporting text in `OnSurfaceVariant`. Interactive
rows have a keyboard focus outline and a 24dp `OnSurfaceVariant` end
chevron. Unavailable rows omit the activation action and chevron.

Keep header Back available, including in the compact top app bar in a short
window. Focus Back on keyboard entry into the panel or a draft. Use the
[shared compact panel transition](../shared/components.md#motion) to open a
draft and return to the batch, with anchored height changes and immediate
settlement at zero animation scale. Header and system Back return from a
batch draft to the same batch scroll position and restore keyboard focus to
the originating row. Back at the batch root or in single-draft review closes
the panel. A bottom-sheet drag, outside-scrim tap or keyboard Escape in a
modal window dismisses directly to the conversation source. Allow addresses,
subjects, actions and errors to wrap at 320dp and 200% font scale in light
and dark modes.

Show the provider, From, recipients, subject, body and available attachments.
Use `bodySmall` `OnSurfaceVariant` labels above wrapping `bodyMedium` values
for draft metadata.
Render selectable text natively with visible links, list markers, quotes and
heading sizes. Preserve numbering in ordered lists and use visual separators
between table cells and line breaks between rows. Open HTTP(S) links in the
browser, `mailto:` links in the system email app and `tel:` links in the system
dialer. Render links containing embedded credentials and links with other
schemes as plain text. Show launch failures in the review panel Snackbar.
Omit non-body markup and keep remote images inert. Load CID
images only from the authenticated draft part route. Fit them within the
panel at their natural aspect ratio, with a maximum height of 280dp.
Distinguish loading from failure.
Open previewable attachments (images, PDFs, video, audio, and UTF-8 text,
Markdown, JSON, CSV, TSV, and log files up to `256 KiB` within the attachment
size limit) in the shared full-screen local viewer above the review modal on
all window sizes, keeping the full-screen container stable across download
loading and failure and offering toolbar `Save` and `Share` actions once the
temporary file is ready. Keep unpreviewable or over-limit attachments
(`> 256 KiB` text, `> 512 MiB` attachments, HTML, archives, and other binary
files) in the `SettingsSheet` file preview with `Save` and `Open with`
handoff, and keep `MailReviewPanel` itself in `SettingsSheet`. Use the same
media type in the attachment row and preview.
Offer `Open in Gmail` or `Open in Outlook` when there is
a provider destination, using the [shared browser transition](../shared/layout-and-navigation.md#external-links).
Use `Sent email` and email-specific details copy for a sent message.
Reuse cached Outlook inline images on reopening the same draft while the
same parts remain available. When Gmail replaces the draft's message, reload
inline images and open attachment previews even if the displayed file names
and sizes still match.
Closing an attachment preview stops its download. Closing review stops its
pending inline image loads.
Reconnect the affected account when the server reports that access is missing.
Keep the reconnect panel open during receipt verification. If navigation moves
away, retain verification of that draft's account. Refresh the draft after
verified success. Refresh mounted mail resources and the observed batch capability
on resume, including a return from pause, and refresh affected resources on
matching realtime changes.

The pinned write footer presents a secondary `Delete` text button before
the filled `Send` button, with 8dp gaps on both axes. Show the footer for
drafts eligible for write actions and keep the shared short-window scrolling
fallback. Send starts only on explicit user action. Delete requires confirmation.
Re-read the draft before a write and show any changed details for review
before another action. Treat a replacement Gmail message as a changed draft.
Keep both write controls unavailable while a write is in progress or its
outcome is unknown. Show `Queued` on a single-draft card, batch row and
draft detail for a server-queued send. Show `Sending…` once sending is in
progress. If an updated batch shows a queued or sending draft, keep that
status and lock writes while refreshing older draft details. A canonical
draft read that confirms `Queued` clears an unconfirmed send. Queued details
say `Queued to send shortly. Status updates automatically once sent.` If the
draft later returns to `Draft`, restore eligible write actions.
Show `Sending…` or `Deleting…` from the start of the corresponding write
preflight until its result or unconfirmed state is available.
For queued or sending drafts and unconfirmed send or delete results,
keep the panel open and offer `Check status` for
the original draft. Show sent or deleted state when the canonical result
establishes it. Present inline status and error notices in `bodyMedium`
and announce changes politely. Use `OnSurfaceVariant` for pending and
unconfirmed outcomes, temporary read failures, throttling and temporary send
rejection. Use `Error` for confirmed write failures that need attention.
After Outlook acknowledges a delete, check the original draft before showing
it as deleted. If Outlook requires reconnection, retain the draft and offer
to reconnect its account.

When the mail provider limits requests or confirms that a send was
temporarily rejected, retain the reviewed draft and tell the user to try
again later. Wait for an eligible action or a fresh invalidation before
requesting the draft again. Show one failure message when a read fails.
Resume reads on review entry, foreground return, or a
matching realtime change, following the [shared read rules](../shared/state-and-feedback.md#automatic-retries).

**Mail review acceptance scenarios**

- Lose the send response after Gmail queues the draft. Once the draft read
  returns `Queued`, verify the queued detail and `Check status`. If a later
  read returns `Draft`, verify that Send and Delete are available again.
- Open a batch that contains queued and sent members. Verify the localized
  queued count and sent progress on the card and panel, then verify the
  queued count disappears when the last queued member leaves the queue.
  Verify the `Queued` summary when all members are queued.
- Verify that temporary batch capability, batch details, and draft read
  failures use `OnSurfaceVariant`. Return a provider rate limit or a confirmed
  temporary send rejection. Verify that the panel preserves the reviewed
  draft, explains the temporary outcome in `OnSurfaceVariant`, and waits
  for fresh demand before reading again. Verify a write rejection that needs
  attention still uses `Error`.
- A sent Gmail or Outlook email receives a delivery failure while its card and
  detail panel are open. The status changes from `Sent` to `Bounced` after the
  realtime update. The provider link remains available where supported.
- Fail the first bounce status check on a standalone sent card. Restore the
  connection and open the card without leaving the conversation. Once the
  check succeeds, verify the failed address and reason in review and
  `Bounced` on the card.
- Pause and resume a visible bounced card. Keep its status while refreshing.
  Leave the conversation, disable bounce status and return with the switch
  read pending. Verify that the card shows `Sent` and review shows no bounce
  details before or after the disabled result arrives.
- With a one-email batch visible, its only sent member bounces. The card
  switches from sent progress to `Bounced`.
- With two sent emails and one queued, two addresses on the same email
  bounce. The card and batch panel show `2 of 3 sent`, `1 queued` and
  `1 bounced`. Only the affected row shows `Bounced`. Open it before the
  details refresh and verify the failed Cc and Bcc and their reasons appear
  when available. Back returns to the batch.
- Hold the first summary for a batch card. Report one member's bounce twice
  before returning the old summary. Verify a single refresh shows `1 bounced`
  without opening the batch. A change to an unrelated email does not
  refresh the batch.
- Hold the first detail reads for two emails. Let the batch report that
  both bounced. Return details with a failure for only one email. Verify
  that only the other email refreshes and shows its failed address and reason
  without another notification.
- Expand and collapse long partial and complete lists by keyboard. Check
  long addresses and progress at 320dp and 200% in both themes. Missing
  headers never produce an all-recipient summary. Disabling bounce status
  hides recorded failures and counts while keeping sent review available.
- Filter a mixed batch by `All`, `Drafts`, and `Sent`, verifying full-batch
  counts, bounced email visibility under `All` and `Sent`, and `No drafts left`
  vs `No matching emails` empty states.
- Select ready drafts individually and via `Select all ready`, verify selection
  persists across pages and filter changes without eagerly fetching unselected
  pages, and verify non-ready or newly sent/queued/deleted/reconnect drafts are
  excluded automatically while tapping a row still opens draft detail.
- Confirm bulk Send when `mailBatchSend` has been disabled and verify the batch
  panel closes without calling `POST /api/mail/drafts/send`. Confirm bulk Send
  with `mailBatchSend` enabled and verify partial `sent` + `queued` outcomes,
  unconfirmed `sending`/5xx outcomes locking writes without auto-retry, and
  `rate_limited` / `not_started` items staying selected without a reload storm.
- Confirm bulk Discard across Gmail and Outlook drafts, verifying sequential
  progress, Outlook post-delete readback (including `Reconnect required`),
  early stop on rate limit or auth failure, and wrapping controls at 320dp and
  200% font scale.

### Remote device access

Show a trusted remote-device approval request for this chat in a
[conversation action card](#conversation-action-cards). Use the device name
from the current workspace directory, the requested service scope when a
specific computer service (`Run commands`, `Access files`,
`Forward any reachable TCP port`, `Remote desktop`, or `Resources`) is
requested, or the unified Mac access scope summary when the device uses
unified Mac access, and the request reason as wrapping text.
Show a URL-declared service scope immediately below the device name or loading
skeleton so the card layout stays stable while the directory loads; show the
unified Mac access scope summary above the request reason once the directory
identifies unified Mac access.
Show `Allow for 1 hour` and `Cancel` in
that order. Let actions wrap onto separate rows at narrow widths and large
font scales. Keep a known device name visible during refresh. During the first
read, use the shared skeleton delay. Show the failure in the card and read
again on reopening, foreground return or a device access change.
Use `Action unavailable` when the device is absent, the requested service or
any unified Mac policy is denied, the requested service is unsupported on that
device, a connection-level request targets a per-service device, a
service-scoped request targets a unified Mac device or a device without
service policies, the request parameters are invalid (including
`remoteService=mac`), or the link uses the retired legacy remote-device
approval format.
Refresh the directory on return to the foreground and when device access
changes while a card is visible. Evaluate active grants and expiries across
all unified policies when a device uses unified Mac access, per requested
service when per-service policies exist, or at the connection level
otherwise. Use the current grant and expiry to show `Access allowed` or restore
the approval controls when that grant expires, even while the card stays
visible; changing a denied policy back to ask or allow on another client
restores the card on refresh without requiring a reload.

Disable actions while submitting. `Cancel` ends this request in the current
workspace session. Keep submitting state active for per-service and unified
Mac approvals until the authoritative directory refresh settles after
approval, then show `Access allowed` or send the optional follow-up from
server truth. When a per-service or unified Mac approval races with an
external grant or policy change, reconcile against the current directory
instead of locking an already-allowed request as unavailable.
Send the optional follow-up in the same chat. When the card finds an existing
grant and an unsent follow-up, offer `Continue`. Confirm that the matching
grant is still active before sending. If access expires while checking
Continue, ask the user to approve again. When access changes during an Allow
action, finish checking the current directory before approving or continuing.

With a request visible, grant access and send the follow-up on another
client. Check the original input receipt on a device change and when that
input appears in the same chat. Whether the receipt or the grant arrives
first, show `Follow-up sent` without requiring a tap. If the receipt check
fails, show the check failure and withhold Continue until a successful
check. On an ambiguous approval write error, perform a single bounded directory
re-read: settle the grant and follow-up when server access is active, or show
an approval failure with retry when access is still inactive or the re-read
fails. Refresh alone never grants access or starts a follow-up. Stop
retrying receipt reads when the last copy of the card leaves the screen.
Retry a directory read only for visible requests or an approval in
progress. Check again on return.

Retain the confirmed grant when
delivery is unconfirmed. Check the original input receipt and resend safely
under the shared automatic backoff while the card is active. Recheck the
grant and its expiry before resending. On reopening, returning to the
foreground, or reauthorizing the workspace, re-read canonical device status and
reconcile the same input receipt to show its delivery outcome. Preserve valid
action links as browser links inside tables.

For a trusted Desktop Shell or legacy Computer Use authorization link in an old
reply, show the read-only `Action unavailable` card. Explain that the link is
no longer valid and ask the user to have Okou request remote device access.
Keep the link inert in tables and anywhere a card cannot appear. Preserve
custom labels in the share preview without appending the destination. Never
open a browser, execute a historical callback or infer a device ID from the
retired token or authorization ID.

### Connector and permission requests

Show native connect and reconnect [conversation action
cards](#conversation-action-cards) for builtin and custom connectors. A connect
card can continue with the healthy default account shown on the card (or the
managed connection status on an integration-managed custom connector).
Show `Connected` without a Continue action when the request has no follow-up.
If a queued input appears before or during the card's status check, show it
as sent until a final rejection or revocation arrives. A matching receipt
during the account check settles the request without opening a connect or
reconnect panel.
Refresh mounted cards on return to the foreground, on a matching account
change, and when realtime reconnects and needs to catch up.
When a default account needs attention, authorize that account in
the connector panel (builtin or custom). Use its verified receipt and check that
the same account is still the default before continuing a connect request. If it
is not the default, explain the change beside the current account and wait for
another explicit action. When verification needs to be retried, keep the
originating panel open and keep its Verify action available. Coordinate builtin,
custom, and mail-draft authorization panels exclusively through the shared
conversation overlay lock so at most one panel owns the overlay at a time.

For custom connector connect (`/_<slug>/connect`) and reconnect
(`/custom:<uuid>/reconnect/<connectionId>`) cards, load definitions from
`GET /api/custom-connectors` and support all declared auth modes (`oauth` and
`automatic` via `POST /api/custom-connectors/:id/oauth2/start`, handling both
provider browser authorization with OAuth completion polling and immediate
`connected` receipts; `manual` and `none` via
`PUT /api/custom-connectors/:id/values` with whitespace-stripped secrets,
trimmed variables, required/configured indicators, `FLAG_SECURE` when any secret
field is present, and in-memory field clearing on sheet dismissal). For
integration-managed custom connectors (`oauthConfig.providerAdapter == "feishu"`),
render targeted reconnect cards as `Action unavailable` and read connect status
and completion directly from the connector's managed status fields without
calling `/api/connector-accounts/connections`. Render custom connector
`iconDataUrl` (validated PNG data URLs decoded off the main thread, falling back
to a deterministic FNV-1a circular monogram on absence or decode failure) on
custom connect, custom reconnect, and custom member-approval cards.

Show the connector name and available brand mark, the account display name and
a distinct email or username when available, and `Reauthorization required`
for an account that needs reconnection. Show the workspace scope before allowing
member-wide access. Remove the scope explanation once access is confirmed or
the follow-up is recorded. Read the current account policy and offer continuation
when it already allows the account. Keep malformed and out-of-scope claims inert.
Refresh visible member-wide cards after an account access change, a change to
their builtin connector, realtime catch-up, or foreground return. Read back
an unconfirmed approval on those same refreshes. A recorded follow-up in this
chat settles the card even when another client sent it.

Show single permissions with their connector, permission, and any method,
path and reason. Group a batch review by connector in the adaptive sheet.
Require every batch entry to be valid. Show each connector and permission pair
once, ordered by connector and then permission.
Show existing explicit decisions. Let the user choose one hour, 24 hours,
seven days or always for an allow request. Deny requests have no duration
selector. Use the same [policy menu row](connectors.md#access-policy-row) as
connector settings. Use a transparent Material 3 `ListItem` with
`Access duration` as the title, the current duration as supporting text,
and a 24dp trailing `expand_more`. The whole row opens the anchored 244dp
`WorkspaceMenu`, which marks the selected duration with a check. Selection
and dismissal return keyboard focus to the row. Use the two-line `ListItem`
minimum of 72dp and allow both row and menu labels to wrap at 320dp and
200% font scale.
Use the server's active permission snapshot and save only the reviewed rules.
Use one review and confirmation for the batch and retain confirmed groups
during retry. Keep the chosen duration for a partial or uncertain save within
the active session. On workspace reauthorization, reload canonical permission
decisions and reconcile any recorded follow-up from chat history. The duration
remains editable if the initial preflight fails or the first write is confirmed
to have made no change. Show the local expiration date and time for each active
timed grant. When it expires in an open review, update the decision and
available actions. Refresh a visible review when a targeted connector changes.
Keep the review open and retain the chosen duration when the window pauses.
Refresh policies on return. During any policy refresh, keep the review open
and disable confirmation until the current decisions arrive. If a target is
missing, close the review and show `Action unavailable` on the card. If all
decisions already match and there is no follow-up to send, show the satisfied
status and let the user close the review.

Save a single or batch request without a follow-up. Show `Request saved`
while all decisions still match. Recheck on permission changes, foreground
return and reopening. Skip policy read retries while the card is hidden.
At a timed grant's expiry, use the current default
for that permission. If any decision no longer matches, restore `Review`
and let the user choose a new duration for an allow request. Keep the other
active grants. Only an explicit confirmation may save new decisions.
If a partial save is later confirmed by a policy refresh, release its
duration lock as well. A later revocation starts a new decision.

Refresh the policy before acting. If any permission shown as already
satisfied now needs a write, show the updated review and wait for another
Allow or Deny confirmation. Apply the same rule when an account that showed
Continue now needs approval.

On a failed read, show the status and use ordinary entry, foreground and
applicable account or policy refresh. After a confirmed connection or policy
write, send the follow-up under the original chat input ID. If unconfirmed,
reconcile and resend with shared automatic backoff while active. Recheck the
original receipt and verify the same connection or current policy on retry
and after reopening or returning to the foreground.
Keep ordinary links inside Markdown tables.
Dismiss the conversation's connector authorization sheet when a system
share or notification opens another destination.

### Personal banking access

Valid personal banking requests for the current chat use the shared outlined
action card. Show `Personal banking access`, the requested purpose verbatim,
and `Read-only access · Automation runs off`. Malformed or cross-chat links
remain unavailable; links in tables remain ordinary links. A first read uses
the shared 250ms static skeleton. Retain usable content during refresh. Show a
local load failure and refresh on reopening, foreground return, or an access
update; a disabled banking feature is unavailable and does not sign out the
workspace.

`Connect bank` opens Mastercard Data Connect in Chrome Custom Tabs. Never embed
bank credentials. A returned connection URL is consumed once. On return to the
foreground or an access update, refresh canonical status. Pending connections
show `Waiting for bank connection…`. `Connect bank` remains available to start
a new session when the previous browser visit was abandoned. Institution repair
uses the same browser handoff. Healthy accounts remain usable while other
institutions need repair.

`Select accounts` or `Manage` opens a
[mixed form sheet](../shared/components.md#mixed-form-sheets). Show the purpose,
read-only scope, repair notices and healthy account checkbox rows. Account names
and institution/type/last four digits wrap. Use the shared policy menu row for
`1 hour`, `24 hours`, `7 days` (default), and `30 days`. Start a new request
with no accounts selected, including when access covers another purpose.
`Manage` shows the matching grant. When the user taps `Change`, prefill
only healthy accounts from the displayed grant if it is still current and
unexpired. A tap at or after its deadline opens an empty selection.
Disable `Allow access` until at least one account is checked.

Keep the selection and duration in the open editor through refresh, grant
replacement and expiry. Remove unavailable accounts from the selection.
New, repaired and returning accounts stay unchecked until selected, even
before the first checkbox interaction. Apply edits in order. If the user
unchecks an account and immediately taps `Allow access`, exclude that
account. Submit only the remaining checked, eligible accounts. An empty
selection never submits. `Cancel` and Back return focus to the originating
card action.

`Allow access` waits for confirmation before showing the active account count
and local expiry. Changing access preserves the draft on failure. `Revoke` uses
the shared destructive confirmation dialog explaining the workspace scope.
After a confirmed `Revoke` from this sheet, clear the account selection,
including any accounts prefilled by `Change`. Require a new choice before
allowing access again. Keep the draft if the revocation fails.
On a failed or ambiguous save, connect, or revoke write, perform a single
bounded canonical status re-read. If the live status shows the submitted save,
revoke, or connect session took effect, settle to that authoritative server
state without showing a write error; otherwise keep the draft open and show the
write failure (or read failure if the re-read itself fails) without locking the
card behind a separate unconfirmed write state. After workspace
reauthorization, mounted cards re-read canonical banking status from the server
and reconcile follow-up receipts from chat history.

At the grant deadline, remove the active summary, `Continue` and `Revoke`
from the visible card and sheet without waiting for an update. This includes
split-screen windows that are still visible while paused. Dismiss the revoke
dialog if the grant expires or changes. On confirmation, check that the
displayed grant still matches the latest known grant and has not reached
its deadline, even if the dialog is still visible. An open summary returns to
an empty selection on expiry. Refresh from the server on foreground return.

After verified matching access, `Continue` explicitly sends the requested
follow-up; allowing access never sends it automatically. Recheck access and
the existing event receipt before sending. The same card reuses its event
identities across reopening and process recreation. Show the recorded
outcome or `Check status` for an uncertain send.

Acceptance: exercise connect/pending, healthy selection and duration, repair,
active access/change/revoke, load failure, feature unavailable, response loss,
repeated `Continue`, and foreground/realtime updates. Check duration-only edits,
account removal and return, revocation during an edit, expiry without an
event and taps on `Change` or revoke confirmation at the deadline. Verify
light/dark, 320dp at 200% font scale, and a compact-height sheet with every
action reachable. Check the leading account mark and confirm that a failed
save stays next to the footer actions after scrolling the account list.

### Cloud Browser input requests

Promote a valid Cloud Browser input link from the current conversation to an
inline [action card](#conversation-action-cards). Keep links inside tables inline
and show Action unavailable for invalid, cross-conversation or inaccessible
requests. Use the supplied title and reason when present. Show the destination
origin as text so the user can identify the website before entering values.

Use Enter input and Cancel on a pending request. Open a
[mixed form sheet](../shared/components.md#mixed-form-sheets) with Cancel and
Apply. Check the live website controls first and show their labels,
descriptions, requirements and available options. Text, number and date/time
controls allow editing. Date and time offer native pickers alongside typed
input. Select, radio and checkboxes
respect disabled choices. Range and color use the current website value as
context and require explicit confirmation or an edit when required. Show color
presets as 24dp circles with a 1dp `Outline` edge in 48dp touch targets.
Use 4dp spacing horizontally and vertically when the presets wrap. The
selected preset draws an 18dp check in black or white, choosing the one with
the higher contrast against the preset fill and maintaining at least 3:1 in
both themes. Typed hex values also update the checked preset and color preview.
File controls show the current selection and offer Keep, Choose files and
Clear as applicable. Use the system document picker and indicate the allowed number and
combined size. Use the accepted MIME types, including types Android can resolve
from the site's file extensions. For a number that starts with a decimal point,
submit the equivalent value with a leading zero. Values are applied to the
page without submitting the website form.

Use Apply to validate the current draft. Show missing or invalid values
beside their fields and reveal the first invalid field. Keep the draft and
let the user retry after correcting values.

After a website validation rejection, keep editable values and offer to check
the website again before applying. Keep values whose controls still match and
ask the user to review reset controls. Use the secure window policy for
password or one-time-code entry. Mask passwords on entry with a temporary
reveal control. Keep all draft input in memory and clear it on closing,
cancelling or settling the request. The conversation receives only the
original success or cancellation follow-up.

On an ambiguous apply or cancel write error, perform a single bounded canonical
status re-read: continue when the server reports the matching settled state,
show `Applying` with `Check status` when the server reports processing in
progress, or show a write failure when the request remains pending or the
re-read fails. Offer `Check status` when the server reports `Applying` or when
follow-up delivery is unconfirmed. Distinguish applied, cancelled, changed,
uncertain, expired and unavailable outcomes. Refresh visible requests on return
to the foreground and on remote changes. Keep known request details visible
while refreshing and after a temporary read failure. A settled request with a missing
follow-up can continue the conversation using the original event identity. Keep
a confirmed rejection or revocation for that input on foreground and remote
refreshes.
The delivery flag alone cannot turn either outcome into a sent or unconfirmed
follow-up. A queued input can still be rejected or revoked later. If a local
send was refused before any input was recorded, check a newly reported
input from another client without sending again.

Acceptance: exercise pending, failed reads, validation rejection and refresh,
applying, success, cancel, changed target, uncertain delivery and expired
links. After a queued follow-up is revoked, return to the foreground with the
receipt service unavailable. Test both a revocation already confirmed by a
status check and one first seen in the chat history. Verify the card still
shows `Follow-up revoked` without Continue or Check status. Check keyboard
focus return, all field types, secure entry, and keep/replace/clear through
the system picker. Check that
an empty required field is quiet until Apply and that the selected color
remains recognizable against light and dark fills. Verify light and dark
appearance, 320dp at 200% font scale, and compact height with footer
feedback and actions reachable.

### MCP form elicitation requests

Promote a valid MCP form request from the current conversation to an inline
[action card](#conversation-action-cards). Keep table links inline. Show Action
unavailable for invalid, cross-conversation or disabled requests. Show the
request title, source when supplied, and message.

For a confirmation without fields, use Submit and Decline on the card. For a
single required choice with up to four options, show the labeled native radio
rows directly on the card in server order. Start from the supplied default or
no selection. Keep Submit disabled until an answer is selected. Changing the
selection only edits the answer. Submit sends the selected value, including
when the option itself says “Don't allow”.

For other forms, Answer opens a
[mixed form sheet](../shared/components.md#mixed-form-sheets) with Cancel and
Submit. Show field labels, descriptions, required indicators and defaults. Use
native choice rows or a menu for a single choice, checkboxes for multiple
choices and booleans, and editable text for numbers and strings. Date and date-time fields also offer
native pickers. Picker edits use the device time-zone offset at the selected
date and time. A local time skipped by a clock change advances by the gap.
Manually typed date-time values include an explicit offset.

Show validation beside the affected field after the first submit attempt.
Keep the draft in memory while the sheet is open. The sheet's Cancel closes
the editor and returns keyboard focus to Answer without sending a response.
On the card, use Decline to answer for forms and Decline for confirmations.
Offer Cancel request as a separate text button on every pending card.
Declining explicitly refuses the request. Cancelling dismisses it without
making a choice. Neither sends any field values. Show Response
submitted after a receipt or matching transcript event, including answers from
another client. When delivery is unknown, lock all responses and offer Check
status. An ordinary read failure recovers automatically when the conversation
is revisited or refreshed. Preserve a known request during refresh.

Verify editing a choice before submission, refusal and cancellation with an
unfinished draft, local sheet dismissal, field validation, a response from another client,
and an unconfirmed response next to the footer's Check status action. In light
and dark themes, verify that long labels wrap and that every field and action remains
reachable at 320dp and 200% font scale and in compact height.

### Cloud Browser authorization and usage resets

Use [conversation action cards](#conversation-action-cards) for Cloud Browser
authorization and Codex usage resets. Check the browser request against the
source chat before enabling Allow Cloud Browser. Show failed reads in the card.
Refresh visible requests on reopening, foreground return, or realtime catch-up,
including after failed approval or unconfirmed follow-up delivery. Cancel is
available on a ready request awaiting approval and keeps it inert in the
current workspace session. After authorization, use the request ID to send or
reconcile the optional follow-up under shared automatic backoff while active.
Read back an uncertain authorization by the same request ID after an ambiguous
write error. If the readback confirms authorization, continue immediately; if
the request is still pending or the readback fails, keep `Allow Cloud Browser`
available (which always re-reads canonical request status before writing).
If an already-completed request has no recorded follow-up and no pending
Android submission, use its original Continue action.

Show the linked Codex account's usage windows, renewal and reset credits.
Keep the account summary visible while checking, applying, or recovering a
reset and when showing its outcome. Explain that usage resets are unavailable
for a linked non-Codex account.
Refresh visible reset cards after model account changes and on return to the
foreground. Refresh the account immediately after a confirmed reset and keep
the confirmed outcome visible while the usage information updates.
Keep the last account details visible during refresh and on a retryable read
failure. Disable reset until a current account read succeeds.
Use the shared reset confirmation with the account label and verify the
account again before submitting. If the workspace reauthorizes, mounted reset
cards reload canonical account status from the server and require confirmation
again. Once submission starts, `Check original reset` checks an uncertain
result with the link's original idempotency key, including when the account has
since used its last credit. Show a distinct outcome when the request was already
redeemed.

### Billing and Link Wallet handoffs

Use [conversation action cards](#conversation-action-cards) for workspace plan
and Link Wallet handoffs. Show the workspace plan card for trusted billing
plan links. Presentation-paywall links retain their own destination. Read
the current plan, show its display name, and refresh while visible on a
billing change or realtime catch-up. Show `Couldn’t check the workspace plan.`
when the status read fails. Open plan comparison
using the [external link rule](../shared/layout-and-navigation.md#external-links)
when upgrades are available.

Use native status cards for Link consent, Link spend approval and hosted
verification links. Link consent requires a state that supports status readback.
Before the first status arrives, use the conversation action card skeleton
with the `Checking request…` accessibility label.
Open the original provider link using the
[external link rule](../shared/layout-and-navigation.md#external-links).
Recheck typed status on return
and on a wallet change for this workspace. Use the shared bounded retry policy
for transient status read failures. If a status read ends in an error and the
card has never received a status, show `Couldn’t check authorization.` and
keep the original Link consent or spend link available. Also keep the original
spend link available when the chat reports that spend status is unavailable.
During a refresh of that status, show `Checking request…` and disable the
provider link until the read settles.
Label these fallback actions and hosted handoffs `Open Link`. Pending approval
and `Approved. Waiting to continue.` are distinct statuses. Completion comes
from the verified status. After verified consent, offer Continue for an explicit
follow-up in the source chat using the returned authorization ID as its stable
input ID. Keep Continue visible and disabled with `Checking request…` while
verifying or sending. A failed or unconfirmed send keeps Continue available if
the same consent is still authorized.
On Continue, reopening, foreground return, and a wallet change, check the
known input receipt before refreshing provider consent. The original receipt
settles delivery even after consent expires. After workspace reauthorization,
mounted cards re-read canonical provider status and reconcile recorded
follow-up receipts from chat history. Only an explicit Continue can submit,
after verifying the exact authorization again. Keep the original follow-up text
when retrying the same input.

### Action card acceptance

- Open browser input, an elicitation form, bank account selection, a permission
  review and a Codex reset in turn. Move the source off screen. Verify there
  is still one usable surface and that a changed account or permission cannot
  be confirmed against stale details. Dismiss and reopen from a repeated link.
  Route to another chat and verify no overlay or focus follows the navigation.

- Follow a trusted uppercase chat UUID with a message anchor. Verify it opens
  the conversation at that anchor. Compare remote-device approval links with
  and without a trailing slash. Both show the approval for the current chat.
  A Plan Upgrade link from a trusted platform host offers the upgrade action.
- Test custom connector connect (`/_<slug>/connect`) and reconnect
  (`/custom:<uuid>/reconnect/<connectionId>`) cards across `oauth` (browser
  authorization + completion poll), `automatic` (immediate `connected` receipt),
  `manual` (secret/variable inputs with `FLAG_SECURE`, obfuscation, configured
  hints on reconnect, and clearing on dismissal), and `none` auth modes. Verify
  integration-managed (`feishu`) custom reconnect shows `Action unavailable` and
  connect uses managed status fields without account-list calls. Verify valid
  PNG `iconDataUrl` rendering and deterministic monogram fallback on custom
  connect, custom reconnect, and custom member-approval cards, exclusive overlay
  locking with mail draft reconnect, and layout reachability at 320dp, 200% font
  scale, and dark theme.
- Open a reply with retired Desktop Shell and legacy Computer Use authorization
  links (bare relative and labeled absolute with a follow-up). Check that both
  cards show remote device guidance without controls. Verify that table labels
  stay plain text, code remains literal and a valid remote-device approval link
  in a table still opens its browser target.
- Review a permission batch containing repeated pairs. Verify each pair is
  listed once in order. Add a malformed duplicate and verify the action
  becomes unavailable.
- Open the same request across clients, then a second message with the same
  link. Verify one input per request. After a refusal, hide, refresh and reopen
  the card. Verify no automatic send or repeated grant. Check rejected and
  revoked outcomes in light and dark themes and at 320dp with 200% text.
  While the card is visible, replace a queued input with a rejection or
  revocation. Verify its label changes, the other request stays independent
  and neither the grant nor the follow-up is sent again.
- Revoke a queued follow-up before its send response returns. The card
  displays the revocation immediately and keeps it on return. The late
  response does not refresh the chat as a successful send would.
  Repeat while switching chats and during a retry wait. Check that another
  request in the same chat stays independent.
- Expire the workspace credential during a follow-up. If the action is still
  allowed and the receipt confirms it is missing, verify it sends once after
  renewal with the same input identity. If the receipt records delivery or the
  prerequisite is gone, verify there is no resend.
- In light and dark themes, compare all action card groups. The containers, body
  text, and primary and secondary action styles match. A failed confirmation
  uses the error role and is announced. A browser launch failure shows the
  Snackbar without replacing the card's status or changing its height.
- At 320dp and 200% font scale, long descriptions and labels wrap, every
  action remains reachable, and wrapped controls keep 8dp gaps. Inline
  primary actions precede secondary actions. The review footer ends with
  confirmation, even when it spans two rows.
- Open the duration menu using a keyboard. Check the current option and move
  through the alternatives. After selection, the row reflects the new
  duration and regains focus. Dismissal also returns focus and keeps the
  current duration. Confirm the review to submit the selected value.
- Hold a first read. The placeholder stays hidden for the first 250ms and
  then shows one static, accessibly labeled bar in the reserved slot. Repeat
  with reduced motion enabled. A refresh with usable data retains the data.
- Open cached history with workspace authorization pending. Verify that
  valid action, Mail, and Browser Session cards show the delayed placeholders.
  Verify the pending Browser Session has no open icon. Finish authorization
  and verify that the real card state takes over. Route an incoming share or
  notification during connector verification. Verify the sheet disappears
  and the same receipt can still settle. Tap a notification for the current
  chat and verify its review and form panels close. While a new chat's first
  send is unconfirmed, verify that links without an available destination
  handler are plain text and linked images still open in the gallery.
- Open a queued draft from a conversation card and from a batch. Verify
  `Queued`, the queued explanation in the detail, `Check status`, and
  unavailable write actions. Verify `Sent` after a manual check or a
  matching realtime update. Compare with a draft whose status is `Sending…`.
- Tab to a batch member and open its detail. Check the compact transition,
  row typography, touch targets, end chevrons and keyboard outlines on both
  batch and attachment rows. Press Back and verify the batch retains its
  scroll position and keyboard focus. Open the member again and dismiss
  from inside the detail. Verify the conversation source is restored
  directly. Repeat Back in a short window and repeat with reduced motion.
- Lose the response to a mail draft deletion. Verify that `Check status`
  can still read the draft and both writes stay unavailable after reopening
  the panel until the server confirms the outcome. Verify an announcement
  beginning `Couldn’t confirm whether this draft was deleted.` Repeat with
  an unconfirmed send and the corresponding email copy.
- Acknowledge an Outlook deletion and return a draft that requires
  reconnection on the next read. Verify the review offers `Reconnect`.
  Hold mail reconnect verification, stop the app, and verify automatic
  retries resume in the foreground with the same receipt.
- Replace a Gmail draft attachment with the same name and size. Verify that
  an open preview reloads in place without stale content. Repeat the
  replacement just before tapping Send and verify the panel shows the changed
  draft for review before sending. Open a PNG attachment served as
  `application/octet-stream` and verify that it opens in the full-screen
  zoomable image viewer with image Save/Share actions, and verify PDF, video,
  audio, and Markdown/text mail attachments open in their shared full-screen
  local viewers while unpreviewable or over-limit attachments (such as `.zip`
  or `> 256 KiB` text) stay in `SettingsSheet` and a single Back returns to
  `MailReviewPanel`.
- Open a styled email with a document head, a link, a list, a quote, a CID
  image and a remote image. Verify that only body content is shown, text can
  be copied, only the CID part loads, and provider handoff uses the correct
  account or message. Repeat with a failed replacement part read.
  Verify that email and phone links open the corresponding system app and
  unsafe links remain plain text. Verify row and cell separation in a table
  and numbering in an ordered list. Reopen an Outlook draft and verify its
  cached CID image can be displayed without downloading the same part again.
- Hold the batch capability read, then resolve it as enabled and disabled
  in separate visits. Verify the pending skeleton, inline routing, and Find
  results. Return from a pause without stopping and verify mounted mail
  refreshes. Tap an unavailable inline batch twice and verify that the
  second tap opens the ordinary link directly. Return to a confirmed missing
  standalone batch and verify it stays a link without another batch read.
  Fail the capability read for a different card and tap it to retry.
- Open a batch with more than 20 drafts. Verify page order, unavailable
  member positions, current-page reads and retained position and focus
  when returning from a draft. Hold Send and Delete in preflight and verify
  that the corresponding pending label is shown and writes stay disabled.

## Inline images and video

Render complete Markdown image nodes (`![...](...)`) in replies and independent
Markdown readers in their authored order, on a separate row in
their paragraph, list item or table cell. Angle-bracketed and usual
destinations use the same rules. Use the same node across streaming
and history, with incomplete syntax still following streaming-text
rules. A reply can consist entirely of an image or video. Collapsed earlier
replies show their summary and expand to their original media.
In user message text, raw editing, literal code, escaped syntax
and raw HTML use the applicable text behavior. User image, video, and audio sending
uses attachments. Instructions and workflow edit surfaces keep
source editable, and workflow notes remain plain text in details.

### Image and video states and access

If another destination takes over while a reply image or video is
opening, cancel the pending tap. On wide screens, open Settings during
the tap and return to the conversation. Verify that the viewer stays
closed and playback waits for a fresh tap.

Use alt text, then an authorized filename, then `Image` or `Video` for the
accessible description. Start thumbnail or poster work on viewport entry,
using the [shared image cache](artifacts-and-sharing.md#shared-image-cache).
Coalesce concurrent source reads.
Resolve referenced `/artifacts/...` media (including extensionless references)
for its current immutable file version and MIME type, and classify public
HTTPS video URLs by video path extension (such as `.mp4`, `.webm`, `.mov`,
`.m4v`, `.mkv`, `.3gp`) without downloading original video bytes while
scrolling. Retain ordinary unavailable states on terminal denial or deletion.
These outcomes retire the visible resource, not previously cached image or media
bytes. For public HTTP(S) media use Android transport policy, size-appropriate
decoding and credential-free media requests.

If a separate thumbnail or poster check fails temporarily, keep the confirmed
thumbnail while the original version still matches. A confirmed new
original version clears an older thumbnail and keeps the action to open
the authorized original.

For inline videos and sent video attachments, load local extracted video frames
(when a readable local attachment file exists or retained from upload in the
shared image cache) or independent poster art via the
persistent image cache; never fetch original remote video bytes during transcript
scrolling. Render a centered circular Material 3 Play badge over available poster
art, or a playable fallback video tile (`videocam` / Play badge, description, and
`Play`) when no poster exists. Tapping Play on an inline conversation/Markdown
video tile (without an overriding outer link) or a sent video attachment tile
opens the shared [video viewer](artifacts-and-sharing.md#video-and-audio-playback)
and starts playback immediately for that initially opened video. Sent video and
audio attachments with a readable local file play directly from local storage
without redundant network transfers. Realtime chat artifact catalog updates
refresh actively visible inline and attachment images in place without flashing
placeholders when their confirmed version is unchanged.

| Status                      | Frame body and action                                                                                                                                           |
| --------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Waiting                     | Static icon, description and `Loading image…` or `Loading video…`. Offer original only when authorized.                                                         |
| Thumbnail or poster ready   | Fit the full image or video poster (with centered Play badge for video). Clear loading text and semantics. Authorized original is actionable, otherwise static. |
| Missing or failed thumbnail | For images, keep frame, description, `No thumbnail`, and `View original` or `Open link`. For videos, show a playable fallback tile with description and `Play`. |
| Restricted or invalid       | Retain public description and `Image unavailable` or `Video unavailable`. Hide restricted addresses and file metadata.                                          |

The full status, description and operation form one announcement.
Keep the same position and focus when it changes. An authorized
outer link owns the whole tile target. Direct original opens the
shared [viewer](artifacts-and-sharing.md#image-viewer). Return to the
same tile, or its reply or transcript if the target is gone.
Deduplicate an artifact card for the same inline node. Keep multiple
intentional body references in order and standalone results available
in resources.

Standalone Markdown artifacts use their authorized view. Find can match
available alt text or filename. Search, list and
notifications show text and fetch images when entering the content.
Find shows only the first hit in a reply, but keeps distinct replies
independently targetable. If a block changes, target its reply, or
use the origin's ordinary unavailable result.

### Image frame and motion

Use the lesser of 240dp and available body width at 10:9. Allocate at
least 144dp content width to a table cell with an image and keep
table horizontal scroll. Align to the start of the owning paragraph,
list, timeline or cell, with 12dp between peers. Fit full original
aspect ratio. Use 12dp corners, `SurfaceContainerHigh` frame and 1dp
`OutlineVariant`. Placeholder uses a 20dp supporting icon, 14/20sp
medium description up to two lines, 12/16sp status, 4dp gaps, and
12dp padding. Action text uses the main color.

Below ten base-font units inside the frame use 8dp padding, one
description line and short status `Loading`, `No thumbnail`, or
`Image unavailable`, with action on its own line. Omit the placeholder
icon. Below six units prioritize status and action while retaining
the full description for Find and TalkBack. The external-link mark
is 8dp from the top and end edges, on a 24dp circle with 16dp glyph.

Use 48 × 48dp minimum touch target and clipped native ripple. Keyboard
and Find use 2dp `OnSurface` outline offset 2dp around the frame.
Initial visible thumbnail success fades alpha 0–100% over 150ms with
entry deceleration. Reused images, scope changes, and access loss
update immediately. At reduced motion replace the placeholder
directly. Retain measured frame, anchor and focus.

## Code and diagrams

Keep fenced and indented code in the same style of card in its reply.
Use `Code` for indented blocks and preserve the content after removing
Markdown indentation, including blank lines and original line endings.
Syntax-highlight where the
declared language is supported. Otherwise display source and its
language label, defaulting to `Code`. HTML and Shell render as source
and math follows Markdown rules. Preserve source whitespace, LTR
ordering, and line breaks. Inline code stays with body text.

Apply color only, with at least 4.5:1 contrast, for JSON, Kotlin,
JavaScript, TypeScript, JSX, TSX, Python, Java, Rust, Go, SQL, HTML, XML,
CSS, Shell (including Bash), YAML, TOML, Markdown, Swift, C, C++ and diff.

- Show all source up to 12 lines, then the first 12 and the footer
  `Showing 12 / N lines` with `View full code`. Count source breaks, with CRLF
  as one, consecutive empty lines included and a last unterminated
  line included. Append received text even if its fence never closes
  after finish, stop, or interruption. At line 13 add the footer in
  place, then update the count. Color updates preserve geometry.
- In assistant replies with `markdownHtmlPreview` enabled, reserve a 96dp
  `SurfaceContainerLow` placeholder for an open `html-preview` fence while
  streaming. Once the closing fence arrives, replace it with one content-sized
  static WebView, even if more prose is still arriving. Do not load partial HTML.
  The conversation owns vertical scrolling. The view cannot run author scripts,
  navigate, or request network resources. Only embedded images and authorized
  inline image data can appear. Keep ordinary `html` examples, disabled previews,
  interrupted open fences and failed previews readable as code. Verify all four
  cases, a closed preview followed by streamed text, and width changes.
- Keep source until the Mermaid fence closes and its local preview is ready.
  Render supported flowcharts, sequence, state, class, entity-relationship,
  XY, pie, Gantt, mindmap, and timeline diagrams in current and earlier replies.
  When ready, fit the diagram in the same container with `Show source` / `Hide source`.
  Preserve source visibility when it has focus, selection, horizontal
  scroll or full-code viewing. Use code preview and full-code
  behavior for expanded source. Diagrams open in single-image viewer
  mode for pan, zoom and Back. For invalid diagrams, unsupported syntax
  (including Gantt calendar exclusions), other diagram families, or diagrams
  beyond the preview budget, keep copyable source and show
  `Couldn’t render this diagram` once in that block. Rerender after valid source changes.
- When opening a diagram, show the preview immediately. Redraw from the
  opened source and colors for zoom and PNG export, up to 4096px per side
  and 4 million pixels. Keep the preview if a sharper render fails.
  Use the [image toolbar](artifacts-and-sharing.md#frame-and-app-bar)
  with `Share image` and `Save image`. Share a read-only PNG through the
  system chooser and save through the system document picker. Keep the
  actions disabled during preparation and export. Show save confirmation
  or failure in the viewer. Cancelling the picker returns to the diagram.
  Follow the [live destination rules](../shared/layout-and-navigation.md#primary-page-transitions)
  during Back previews. Defer the larger render until the viewer is
  interactive and discard a picker result delivered to an inactive viewer.
- Give default chart labels `OnSurface` or `OnSurfaceVariant` and keep axes,
  borders, and gridlines visible on the card. Keep categorical and status hues
  distinct in both appearances. Use toned fills for dark appearance and verify
  labels drawn on fills, including pie percentages.
- Preview source scrolls horizontally while vertical scrolling
  belongs to the conversation. Full code scrolls independently on
  both axes and uses native selection. Start at the first line.
  Track preview and full-code positions separately. Follow streamed
  lines only at the end without selection. Keep point of view and
  selection when reading earlier lines.
- Show Full Code full-screen on phone or in compact height, and in
  the conversation pane on wide with expand/collapse to full screen.
  Preserve the code viewport on resize and clamp to reachable edges.
  If a resize hides the fullscreen control, move its focus to Back.
  Back closes the reader and restores the source block's horizontal position
  and action focus, or the originating reply when removed. Toolbar and
  predictive Back from expanded Full Code finish a full-window exit before
  settling in the two-pane layout. The expand and collapse controls reflow
  the same reader in place.
- Copy full received code contents at the time of tap with original
  spacing and line breaks. Android 13+ shows system feedback. Earlier
  versions show `Code copied` in the reading region. Show `Couldn’t copy code.`
  on error. Announce language, preview count and actions as a block.

| Element           | Specification                                                                                                                                                                                                                                                                                                                                                                    |
| ----------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Code card         | Reply width, 12dp block gap, `SurfaceContainerLow`, `OnSurface`, 1dp `OutlineVariant`, Material 3 Medium shape (12dp), 0dp elevation.                                                                                                                                                                                                                                            |
| Header            | At least 48dp, 12dp start, 4dp end and 4dp action gap. Use 12/16sp `bodySmall` supporting label. Standard Copy `IconButton` with 24dp `content_copy`, 40dp state layer and 48dp target, outside horizontal scroll.                                                                                                                                                               |
| Source and footer | Monospace 14/20sp weight 400, tabs four columns, 12dp sides and bottom. Footer has 1dp divider, header insets and 48dp minimum. Use supporting `bodySmall` count, default `TextButton` at end, and wrap to separate lines if needed. Diagram error uses 12dp sides and 8dp below.                                                                                                |
| Code tokens       | `OnSurface` plain, `Primary` keyword, `Tertiary` string, `Secondary` number, `OnSurfaceVariant` comment. Use `OnSurface` fallback to meet 4.5:1 in both themes. Native selection and 2dp inset `OnSurface` focus.                                                                                                                                                                |
| Diagram           | Centered, aspect fit, 480dp max wide by 240dp max high. Insets 12dp at sides and bottom. At least 48dp touch height, ripple clipped at 8dp. Nodes use `Surface` / `OnSurface`, emphasis `SecondaryContainer` / `OnSecondaryContainer`, edges and labels `OnSurfaceVariant`. Check lines 3:1 and text 4.5:1. Opening source uses 8dp above it and animates affected content size. |
| Full code         | `Surface` through safe area, 16dp content inset, small app bar with default `titleLarge` (22/28sp) title, Back then end-side expand/collapse and Copy. Native icon targets, 1dp `OutlineVariant` pane divider and source-pane feedback.                                                                                                                                          |

## Find messages

Use the [250ms fade-through](../shared/components.md#motion) when opening
Find, jumping to a match, returning to results and closing Find. Keep the
query, result position and existing keyboard behavior across these changes.
Predictive Back from Find results uses the fixed-position fade in
[Motion](../shared/components.md#motion). Cancelling keeps the query, selection
and result position. Back from an open match returns to Find results on release.
When Workspace Search and Find are both open in a wide layout, system Back
previews and closes Workspace Search first. Find keeps its results or selected
match while Search moves. Find's toolbar Back still acts within Find.

Search the loaded snapshot at entry, covering current chat user and
Okou text (including displayed feedback quotes, suggestion summaries, feedback
notes, and inline reference titles), available earlier replies, alt text and
visible filenames.
With an empty field, list sent requests and show the type for attachment-
or reference-only messages. Trim the query, collapse whitespace, and compare
case-insensitively after IME commits. For each hit, show the sender and first
matching excerpt. Announce the localized match count through the search
field's accessibility state. Clearing restores browse and input focus.
Cross-chat messages use workspace search.

Group browse and keyword results by the message's local calendar day, newest
first, using the same headings as the
[artifact catalog](artifacts-and-sharing.md#artifact-catalog). Show Today and
Yesterday, then localized month and day for other dates in the current year
and include the year for dates in other years. Omit weekdays and empty groups.
Show only the local clock time in each dated row, following the device's hour
cycle. Use the matched message's own time even when the reply and request are
on different dates. Place messages with no usable time in a final
`Date unavailable` section without a row timestamp.

If Find opens before the first transcript is available, use the conversation
history read and its loading or failure feedback. Once a snapshot is available,
use the shared empty state for `No messages to search` when there are no
requests to browse and `No matching messages` for an empty keyword result.

Use the integrated 56dp-minimum [shared search
pill](../shared/components.md#search-bars-and-filters) (with leading Back and
trailing Clear `IconButton`s, 16dp horizontal outer margin, 8dp top and 4dp
bottom padding) within the 720dp content cap. Results and browse turns use
16dp-inset Material 3 segmented [list rows](../shared/components.md#list-rows)
scrolling under the fixed field and accommodating IME, so card outer edges
align at 16dp while row text sits at a 32dp inset. Use the shared date-group
heading and segmented row treatments. Show timestamps in `bodySmall` and
`OnSurfaceVariant`, at the end of the row or below the content in narrow
layouts and at larger font sizes. Use default row typography and max two lines
for a result excerpt or request title. Bold matched text. Expose full content.
Use full page on phone and detail pane on wide.

Open a hit at its highlighted block, expanding its turn if needed.
Back first restores results, query and row focus, and then returns to
the conversation with recent reading position, draft and task state.
System Back closes IME first, while toolbar Back exits Find directly.
For a missing hit keep current position and show `This message is unavailable.`.
Background sync retains the search snapshot and focus for the visit.

## Conversation resources

Use [horizontal shared-axis motion](../shared/components.md#motion) when
opening Resources, full code, document or video previews, or a contextual
destination such as a linked conversation, and reverse on Back. Use the
[200ms centered fade and scale](artifacts-and-sharing.md#gesture-and-component-behavior)
for image previews. On wide windows use the detail pane. Peer selection in
the list, same-chat anchor jumps, external deep links, first-send promotion,
and resizing the full-code pane update directly.

Align section headings at 16dp with the outer start edge of each segmented
resource group, using 8dp bottom padding before the cards.

More opens Conversation Resources in the same pane. Artifacts first
lists permitted results newest-first, including earlier unloaded
turns. Page at the end without moving the anchor.
Below it list accessible origins, workflows and automations, and
related chats if present. Use confirmed per-chat persisted cache
immediately and sync on open, fetching uncached pages as needed.
When updates arrive during a Related Chats read, finish that read and
keep its feedback in place. Refresh once more for pending updates in
the same conversation.
Show ordinary first-page, top bar, and paging feedback. Preview failure
belongs in the preview. Show full empty only when every section is
confirmed empty, and `No artifacts yet` when only the artifact section is
empty. Remove affected records on revocation.
When a section refresh fails with confirmed results, including an empty
result or one confirmed Related Chats direction, keep its content in place.
Use the Resources Snackbar to announce these failures in completion order.
Dismiss the displayed notice when the list leaves. Announce a still-current
failure that arrives while covered when the list returns. Keep first-read
failures and access-loss feedback in their own sections.

Use up to 768dp width and `titleSmall` (14/20sp, weight 500) headings. Use
8dp top spacing for the first group, 12dp for subsequent groups, and 8dp below
each heading. Use 16dp-inset Material 3 segmented [list rows](../shared/components.md#list-rows)
(and matching segmented loading placeholders) per section (`Artifacts`,
`Origin`, `Workflows`, and `Related chats` combining an originating forwarded
chat with related chats), with a 40dp leading area and 24dp end icon. Use
16/24sp title and 14/20sp supporting text.
Open the resource with its own permitted action. Back restores item
focus and scrolling, then the original conversation anchor. Closing an
artifact preview returns to the artifact that opened it, including after
paging. Keep its original position in the viewport when possible and
scroll it into view if the window became shorter or a pending refresh
moves it. If the artifact is gone, focus the nearest visible artifact
or the toolbar Back button.
Honor focus moves made while the return is pending. Messages and turns
are reached through Find.

## Acceptance scenarios

- Open Find, jump to a match, return to results and close it while the keyboard
  shows or hides. Verify a fixed horizontal position, retained query and anchor,
  and focus on the active page. Repeat at zero animation scale.
- Browse and search Find across local midnight and across years. Verify
  separate day headings for older dates in the current year, headings with a
  year for other years, and clock times on older rows in both modes. Open a hit
  below the first section and return to the same row, focus and scroll
  position. Verify the loading state before the first history read and the
  empty state after a completed search without hits.
- Follow a contextual link and return mid-transition. Verify the departing
  transcript remains readable as it fades, Back restores the origin, and motion
  stays inside the detail pane on a wide window. Repeat in RTL and resize
  during the transition.

- Open a conversation web link and the confirmed Claude terms action.
  Verify the destination opens via Custom Tabs. If Android cannot open
  either link, show the shared error in the source conversation Snackbar.
- Compare scheduled, manual, debug, external, missing source, and
  conversation triggers. Verify one-line source, bubble fallback,
  eligible navigation and a source-only record with no visible body.
- Exercise cached open, history paging and direct hits in collapsed
  turns. Check read attribution at the visible boundary, including
  newer reply and manual unread races.
- With 200 saved positions, revisit an older chat and save a position in
  another chat. Verify the revisited position survives and the least recently
  used one opens at latest. A rejected delete keeps its position.
- Switch chats and receive a reply in the first chat. Reopen it during
  or after background sync. Verify the cached conversation appears without
  waiting for the write and includes the new reply once saved, even if the
  foreground request fails.
- Return to the app while a push is saving a reply. Let the next sync
  receive that reply and a second one. Reopen offline and verify that
  both replies appear once, in order.
- Open a cached chat and delete it on another device. When the deletion
  arrives, verify that both the open transcript and the saved position
  disappear and remain absent after restart. A list refresh that merely
  omits a hidden chat preserves its history and position.
- Deny the history request while checking a stop or validating Continue.
  Verify that the transcript and reading position disappear. Repeat with
  a temporary failure or a newer successful refresh and keep both.
- Collapse an earlier reply containing an image artifact link in a table.
  Verify its card remains available. Show the same artifact in the latest
  reply's table and verify a duplicate earlier card does not appear.
- Compare queued or running with zero, one, and multiple replies,
  completed, stopped and failed. Scroll Stop partially and fully offscreen,
  then back. Verify Stop is actionable in the activity row and the app bar
  shows only Queue when applicable and More, including on initial open.
  Exercise fixed status geometry,
  terminal identity before first reply, and late suggestions.
- Send a steer while an automation is waiting. Verify the prompt appears
  below the previous reply and summary, and only the trigger appears in
  Queue. Search for the prompt before it is claimed and verify Find
  returns to the same bubble after claim. Repeat with Stop before claim
  and verify the bubble stays visible through waiting and the next run.
- Steer a run while a reply is streaming so it abandons that preview.
  Verify that successful completion removes the fragment and shows the
  full saved reply without a refresh.
- Verify the 24dp clearance before the composer at the end of a full
  transcript in all available activity and terminal states, at default
  and large text. Compare a short queued-only transcript with a short
  conversation containing a message. Verify completion after text and
  framed content with zero, single-line, and multiline suggestions.
  Check that late completion and suggestions preserve older reading
  positions, that IME insets keep the last action reachable, and that a
  conversation Snackbar overlays the transcript without changing the
  scroll range and places reading jump 8dp above the Snackbar. Verify Stop
  stays in the activity row when the Snackbar overlaps it.
- Scroll away from the end, then receive a reply while reading older content.
  Verify `Back to latest` and `New reply` both use `SurfaceContainerLow`.
- In light and dark appearance, verify the inline Stop glyph, activity text,
  and Okou completion mark all use the active palette's `OnSurfaceVariant`.
- Hold the first handoff status and recovery details reads. Check that their
  content slots stay blank before 250ms, then show a static skeleton with
  the appropriate accessibility label at normal and reduced motion. Verify
  both cards in light and dark appearance and at 320dp with 200% font scaling.
  Check that hosted and fallback `Open Link` actions retain the original URL
  in a Custom Tab. Reopen a purchase whose status was unavailable and hold the
  refresh. Verify `Checking request…` is visible and `Open Link` is disabled
  until the read settles. Verify a failed plan read shows the workspace plan
  notice beside the last confirmed plan when available.
- Verify categorized recovery and same-account reset recovery.
  Retry an unconfirmed reset and verify it consumes at most one allowance.
  Verify a later server failure merges with the original turn card.
- Compare recovery facts at a 312dp card width and 1.3 font scale,
  below 312dp at default font scale, and at 312dp above 1.3 font scale.
  Verify the latter two cases put each value below its label.
- Lose a confirmed authorization's follow-up receipt. Verify the card
  checks the original input during backoff and on foreground return. If the
  prerequisite is lost, verify the card stops resending. If another client
  records the input, verify the card settles without a second authorization.
  Verify that Link Wallet continues only after tapping Continue, and that
  Continue stays visible and disabled with checking status during verification
  and submission.
- Open a device request with an active grant and no follow-up receipt. Tap
  Continue and verify that the original follow-up settles without another
  grant. Let a timed grant expire with its card visible and verify the
  approval controls return. Refresh the device directory during Allow and
  verify the action uses the new access state.
- Hold connector verification after authorization and check that the same
  panel owns the receipt and can verify it again. Change the default account
  or the permission policy while cards are visible. Verify that the card
  uses the current account and the open permission review updates in place.
  Let a timed permission expire and check that the sheet updates its decision.
- Verify member approval shows the connector and account identity as well as
  a reconnect notice when needed. Lose the approval response, then refresh the
  target and check that confirmed access offers Continue and hides the scope
  explanation. Fail the permission preflight and check that the duration can
  be edited after recovery. Remove a targeted connector and check the review
  closes without applying any further grants.
- Lose the Cloud Browser approval response and its first readback. Verify
  retrying `Allow Cloud Browser` and realtime catch-up re-read and recover the
  original request without duplicating writes. Check that catch-up also
  refreshes ready and failed reads and reconciles pending follow-up
  delivery. An approval completed elsewhere offers Continue without Cancel. During
  Codex reset checks, submission and readback, verify the account summary
  stays visible. Check the unsupported-account notice and verify that billing
  changes update the current plan name and available plan action.
- In light and dark themes, compare a confirmed action rejection or account
  error with a temporary read failure, an unconfirmed outcome with
  `Check status`, and an expired request. Verify `Error` for the rejection or
  account error and `OnSurfaceVariant` for the read, reconciliation and expiry
  notices. Verify that `Bounced` uses `Error` on a sent email resource card.
- Verify a Google AI usage-limit failure shows the active account's known
  exhausted-window renewal times without pilot gating, and that Continue
  remains available with no paid reset offered. Verify `Open Model accounts`
  appears only on the latest credential, reconnect, or provider-quota failure
  card, opens Model accounts while preserving the draft, and returns directly
  to the conversation on Back.
- Exercise streamed inline images and code, restricted media, large
  font, wide code, invalid diagram and full code during streaming.
  Verify selection, exact copy, contrast, clipped gestures, and
  return to the original block.
- In light and dark appearance check color contrast for each supported
  grammar. Open a 13-line indented block nested in a list or quote, copy
  it and return to its focused action. Check the 12-line boundary.
- At 320dp with 200% text and in a wide pane, compare a short key and long
  value column, image cells and alternating rows with Find active. Keep
  short bold and inline code values on one line beside a wide column. Check
  that a short chat link and a hex color each fit on one line with their
  icon or swatch. Copy the table and check that only text is pasted. Verify
  that an image artifact card beside a long value shows a short title
  (`Map`) and type (`Image`) on one line each and opens the image. Scroll
  sideways and use the keyboard to copy one of two tables. Verify the
  accessible action name and the exact pasted text. Start Copy reply and
  Copy table, then Copy code before they finish. Paste only the code.
- Zoom a wide diagram, save and share it, then open the resulting PNGs.
  Check dimensions and labels, cancellation, an unavailable destination,
  a failed share, an inactive viewer receiving a picker result, and Back
  to the original preview.
- In a wide window, expand Full Code. Cancel a Back gesture and verify the
  reader stays expanded. Commit the gesture or use toolbar Back and verify
  the exit continues as the list and conversation return.
- In a wide window, open Workspace Search alongside Find results, then repeat
  with a selected match. Cancel and commit predictive Back. Verify Search
  moves, Find stays in place, and the same results or match remain on commit.
- Open supported diagrams from the latest and earlier replies. In light and
  dark appearance check CJK labels, chart axes, categorical colors and
  percentages, then open a preview, zoom, and verify focus on Back. For an
  unsupported or oversized diagram, open and copy its complete source.
- Open an artifact from Conversation Resources and page the preview.
  Verify the opening row, scroll position and focus on Back after
  shrinking the window or refreshing the list to move the opening row
  past the previous viewport. Repeat with the refresh completing
  after Back, with the opening row removed, and with a manual focus
  move while a refresh is pending.
- Verify GFM strikethrough (`~~old~~`, struck-through links, and literal
  `~100 to ~200`), read-only task lists (checked/unchecked, nested, ordered,
  TalkBack state, Copy output, and Full Code inside a task item), CJK emphasis
  and strikethrough flanking beside quotes and brackets, structured full-border
  blockquotes (wrapped lines, nested blocks, RTL mirroring, Find contrast, and
  standalone card omission), and `HorizontalDivider` rules in light and dark
  appearance, RTL, and 320dp at 200% font scale.
- Verify inline HTML and line breaks in prose, tables, and copied replies.
  Start a block with `<br>` followed by formatted text on the next line.
  Verify the line break, formatting, and matching text in Find and Workspace
  Search. While streaming, check link and card promotion as a complete
  `<br>` or safe inline tag arrives and when a timestamp fallback closes.
  Verify that time labels refresh on time zone and hour-cycle changes,
  including inside emphasis and links, and that invalid timestamps keep
  their labels, including timestamps with omitted seconds or compact offsets.
  In light and dark themes, RTL, and at 320dp and 200% font scale, verify
  swatches in replies, Find highlights and selected Share rows. Check that code
  and escaped examples remain literal. Tap a bare `www.example.com` address
  and verify that `www.foo` stays plain text.
  Tap a Markdown email link and verify the conversation Snackbar on a device
  without an email handler.
- In light and dark appearance, verify inline fractions and scripts alongside
  prose, lists, quotes, and table cells. At 320dp and 200% font scale, scroll a
  wide display equation independently, then continue scrolling the transcript
  vertically. Stream an opening delimiter or math fence through its closing
  token while reading higher in the transcript. Verify that source remains
  readable until rendering succeeds, malformed formulas retain their source,
  and Find and Workspace Search locate the original LaTeX. Check Copy, TalkBack,
  and selection colors in Share. Include a feedback quote with math and a
  Suggestion snapshot containing the same literal delimiters.
- Fail refreshes with cached workflows and confirmed empty or partial
  Related Chats. Verify the Snackbar order and retained content.
  Cover the list with a preview, fail another section, and verify that
  Back announces only current, undisplayed feedback. Refresh successfully
  to clear the notice.
