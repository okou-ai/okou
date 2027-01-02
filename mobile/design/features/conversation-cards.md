# Conversation cards

## Links and trusted actions

Show inline links in `link` blue at the surrounding text size without underline.
Recognize Markdown links, bare `http(s)` addresses and trusted relative links
outside code. Preserve meaningful URL characters and keep trailing punctuation outside
the link, including in CJK text. Follow [external link rules](../shared/layout-and-navigation.md#external-links)
when there is no native destination.

- On Android open bare `www.` domains with at least two following labels over
  HTTPS. Open explicit `mailto:` and `<user@example.com>` links in the mail app.
  Keep bare email addresses plain.
- Link bare addresses in user messages and notes. A URL-like [reference](conversation-content.md#structured-feedback-and-inline-references)
  opens only its bound item. Keep quotes, share selection and snapshot previews
  inert. Long press and drag select without opening. Preserve link and quote
  colors through selection. On Android use the surrounding text color inside
  the focus outline.
- During [first-send confirmation](drafts-and-delivery.md#first-send-confirmation)
  keep actions that require the confirmed chat as plain text. Leave independent
  previews and mail review available. A linked image can still open in its
  gallery if the surrounding link is unavailable.
- In tables keep artifact and valid action links inline. Include previewable
  links in [reading order](artifacts.md#continuous-browsing). Keep examples
  and invalid actions out of the approval flow.

### Streaming and navigation

Open chat and run links in the app. A chat link can select a message.
Device and Gmail approvals require a separate verified request. Restore
the source draft, reading position and focus on return.
On Android use a transparent `OnSurface` chip with a
`16dp` `message-circle` and `4dp` gap. Allow wrapping, accept message anchors
and explain unavailable targets in the source. On iOS use an ordinary inline
link and `Unable to open chat` on failure.

Keep a trailing bare address plain on Android until its end is clear. Closed
Markdown links and emphasis can become active immediately. On iOS show
`Loading request…` with `file-text` for a trusted streaming form. Wait for
completion before activating the form or promoting batch mail and one-run
attachment requests.

### Unavailable actions

Retired links never offer approval. Handle their absolute web addresses
as ordinary links, including in tables. On Android leave unsupported bare
relative paths as plain text.

Keep malformed, wrong-chat and wrong-member requests read-only. On Android
show `Action unavailable` for standalone unavailable cards. Let the full
explanation scroll inside the reserved space when it does not fit, without
opening a review. In a full-size Android question or Options card, center
the explanation under a muted lock mark. Omit empty wrappers and quote
rules around cards. Distinguish `Permission request unavailable`
(`shield-alert`) from `Action unavailable` for connectors (`link`) and
compact forms (`circle-alert`). A Cloud
Browser validation failure offers `Check request status`.
A [plan card](conversation-approvals.md#billing-and-link-wallet-handoffs)
can still open plan details when upgrading is unavailable.

## Conversation resource cards

Use `8` between adjacent cards and `12` between cards and text, including
[recaps](#workflow-recaps) and [Deliverables](#deliverables). Use the shared
[transcript corners](../shared/foundations.md#spacing-shape-and-accessibility)
and flat surfaces. Fill the reply width for preview, action and
[mail cards](mail-review.md#conversation-card-and-link-routing). See
[Gmail requests](conversation-approvals.md#gmail-requests) for account and
attachment consent.

- **Android** uses borderless `CardFill`. Match ripple and focus to the open
  target. Round all corners for a whole-card target and only the top pair for
  a header above a recap or [mail retry](mail-review.md#gmail-read-timeouts).
  Leave the body independent.
- **iOS** uses `Card` with a `0.5pt` `Border` hairline. Pair a leading icon
  with title, supporting line and disclosure or external-link indicator.

On Android make headers at least `48dp` high with `16dp` horizontal and `12dp`
vertical padding. Leave `10dp` after a `16dp` glyph or `40dp` provider tile
(`27%` corners on `FieldFill`). Use a wrapping Medium `Callout` title and
`bodyMedium` supporting text `2dp` below. Leave `12dp` before a muted `16dp`
`chevron-right` for in-app detail or `arrow-up-right` for a browser.
Use `OnSurfaceVariant` for supporting text, temporary read failures, mail
delivery summaries, and pending, stopped, or expired states; `Primary` for live
status; and `Error` only for actionable account or authorization errors,
rejected writes, and confirmed bounces inside review per
[shared error roles](../shared/foundations.md#theme-and-color).

### Result cards

Present results and [sent attachments](conversation-content.md#sent-attachments) in
authored order. Size the card from the link before a preview arrives.
Use the [shared width cap, cover ratio and media tile dimensions](../shared/foundations.md#spacing-shape-and-accessibility).

| Result | Presentation |
| --- | --- |
| Website, slides, PDF or document | Show icon, title and one supporting line such as `Slides · PPTX · 2.3 MB` or `Website · lumina.okou.app`. Omit a repeated address. Separate the cover with a top hairline. |
| Spreadsheet, data, archive, database, audio or text | Use a compact card without a cover. |
| Picture or video | Fit the complete image on a neutral tile. Stack consecutive pictures. Keep the tile size and centered kind glyph during loading or failure. Shimmer while loading and keep the viewer available. On iOS offer `Retry preview` on long press. |

Prefer the supplied cover. When absent, iOS can use a local `1280 × 720`
website snapshot or a Quick Look PDF or deck thumbnail. Use a loading ground,
a kind glyph for no preview and a retry action on failure. Allow opening
independently of cover availability.

On Android center the paper-and-clip illustration and a short explanation in
a document frame with no cover. Use a muted status mark for failed reads or
lost access. Keep a failed media tile recognizable by its kind and explain
the missing preview. Use the short attachment status in Footnote and keep
it above the image count, including at large text sizes. Keep artwork
decorative and the viewer reachable.

### Deliverables

Below a turn's final answer, surface artifacts from collapsed earlier replies
that the answer has not already shown.

- Omit the section when none remain. For one, show its ordinary Result card.
- For two or more, show `Deliverables (N)` and `View all` in muted Medium
  footnote text. Stack plain images together if all are images. Otherwise
  use a horizontal rail of `220`-unit compact cards.
- `View all` opens the `Deliverables` sheet with every remaining item available
  for preview.

### Workflow recaps

Place saved workflows and final confirmation under one reply header after
expandable work. Keep recaps visible when collapsed. Within a run replace an
earlier recap of the same workflow on save, even across follow-ups. Preserve
other workflows, unidentified recaps and prior runs.

- Only the header opens [workflow detail](workflows.md#catalog-and-detail).
  Show a workflow symbol, saved title and distinct short name in monospace.
  Hide the action and chevron when unavailable, unidentified or sharing.
  Restore reading position and, for keyboard or D-pad, header focus on Back.
- Show each connector once in read-only labels. On Android keep each group
  on a horizontally scrollable line so resolving catalog names cannot move
  later steps. Reserve the chevron width when the header cannot open. On iOS
  let labels wrap. Use the same public catalog name or readable alternative
  throughout steps and share previews.
  Number steps in muted `bodyMedium`, use `bodyMedium` Medium (`500`) `OnSurface`
  step titles and muted descriptions, and use `labelMedium` for summary,
  connector, and output labels (`OnSurfaceVariant` on `state-hover` for
  connectors; `OnSurface` text and checks on `state-selected` for outputs).
  Separate outputs with dividers and checkmarks. Wrap long names and descriptions.
- Preserve selection and keyboard focus as cards change. Target the selected
  saved message for [Quote and Fork](conversation.md#selection-quote-and-fork).
  Keep a tapped attachment in its original gallery. Apply [reply actions](conversation.md#reply-actions)
  after the last visible block.
- Find and Copy use readable saved text, steps and outputs without diagrams
  or private identifiers. `Copy reply` and the [Share reply preview](sharing.md#single-reply)
  preserve the order of the cards and confirmation.
  In [conversation sharing](sharing.md#conversation-sharing)
  select each recap and confirmation separately without moving the current
  reply or interrupting follow-ups. Leave incomplete summaries and user
  examples as ordinary messages.

## Conversation action cards

Show a `16`-unit glyph, title and one ellipsized `status · subject` line.
Keep height steady as status changes. One target with a chevron opens review.
Use [the verified request](conversation-approvals.md#review-from-a-chat-link)
to choose inline approval, a sheet, a dedicated feature or web review.
[Interactive forms and Options](conversation-interactive-cards.md) and
[reply recovery](conversation.md#failed-replies-and-recovery) have their own
inline controls.

On Android keep the next message at the same position when a card loads,
refreshes, submits, settles or loses access. Size each card for the current
width, text scale, language and original request. Recalculate on a display
change. Reserve one title line and one detail line, with two detail lines at
130% font scale and above. Forms that open in a sheet, browser input requests
and plan handoffs only need this summary.

A standalone action link can resolve to an approval, a connection or a
mail review. Reserve the same additional action row from the first frame
through any original-link fallback. Reserve one button line, or two at 130%
font scale and above so translated retry labels can wrap. Add `8dp` padding
above and below the label, keep the target at least `48dp` tall and leave an
`8dp` bottom inset. Keep separate controls for quick decisions and mail
retry. With a single target or no actions, vertically center the whole
summary, aligning status and review text with the title. Keep the entire link
reachable when it overflows. Hide unavailable data and remove inactive actions
from focus and accessibility when their replacement is shown.

### Approval sheet

Group status with its tone and glyph, then key-value facts and the full reason
or form. Pin actions below scrolling content. Put the filled confirming action
last, with tonal secondary buttons on Android and outlined ones on iOS.
Stack full-width actions if labels do not fit. Close, Back and swipe never
answer. Follow the [panel dismissal rules](../shared/components.md#menus-panels-and-confirmation-dialogs)
while saving a decision or account selection. Keep progress on the initiating
control and disable competing choices on every copy of that request.

- **Android** keeps one approval, mail or reconnect review open at a time.
  Scrolling the source card away preserves review and progress. On close or
  return, restore keyboard or D-pad focus to the initiating control if still
  available. Leave focus alone after touch input or if the target is gone.
  Leaving the chat closes review and discards unsent edits without undoing
  a submitted decision. On browser launch failure keep review intact and
  show `Couldn’t open a browser.` once in the originating chat’s Snackbar.
- **iOS** uses a native sheet with an inline navigation bar and close button.
  Refresh on activation. Apply
  [AI sharing consent](../shared/state-and-feedback.md#platform-compliance-and-consent-gates)
  before continuing chat.

### Loading and status

Keep usable details during refresh. On Android reserve disabled summary cards
at final height with `Loading request…` or `Checking request…`. Use the
[delayed skeleton](../shared/state-and-feedback.md#skeleton-and-progress-geometry)
with a localized announcement for inline actions, mail and actions awaiting
workspace readiness. [Browser previews](conversation-interactive-cards.md#cloud-browser-session-preview)
show an immediate loading summary.

Use [bounded reads](../shared/state-and-feedback.md#automatic-retries)
without polling. Follow [read failure guidance](../shared/state-and-feedback.md#content-reads)
for first load and refresh. A temporary failure preserves valid selections
and details the user may still see.

For approvals, Options and ordinary questions, close review when access
is lost, the request is missing or the target does not match. Clear
protected details and unsent input. Keep Options and ordinary questions
at `Action unavailable` until a check confirms access or a recorded result
arrives. For approvals, distinguish
[expiry from lost access](conversation-approvals.md#decisions-and-receipts).
Follow [access recovery](workspace.md#access-recovery) if the session ends.

Recheck pending approvals on return, access changes and resync. Refresh
[results](conversation-approvals.md#decisions-and-receipts) that can still
change after a decision. A pending operation alone never reopens approval.

After an uncertain decision, check the original request. For a temporary
read failure, show `Unable to load this request.` with `Check status`. If
the request still offers a decision, require fresh review. Show
`Options changed. Review before approving.` for changed options or
`Decision unconfirmed. Check the request status.` otherwise.

Recheck unanswered Options and ordinary chat questions on activation and
resync. If a temporary failure persists after automatic retries, keep edits.
On Android, keep submission available for authorized requests and announce
`Couldn’t check this request. You can still submit.` For
[questions on iOS](conversation-interactive-cards.md#chat-questions-and-form-controls),
offer `Check status` before accepting an answer.

### Follow-ups

For approvals, follow [Continuing the task](conversation-approvals.md#continuing-the-task).
Before retrying an input the app delivers, check the original request in
its chat. A different request with identical wording has its own outcome.

- After [Cloud Browser input](conversation-interactive-cards.md#cloud-browser-input-requests)
  was applied or cancelled, offer `Continue` only for a missing follow-up.
  Retry just that message without filling or cancelling again.
- For [Options](conversation-interactive-cards.md#options-preview-and-confirmation)
  and [ordinary questions](conversation-interactive-cards.md#chat-questions-and-form-controls),
  the answer itself is the input. Preserve an unsent answer for explicit retry.

Show recorded outcomes on return, including `Follow-up sent`,
`Follow-up rejected` and `Follow-up revoked`. For continuation actions use
`Chat continued`, `Continuation rejected` or `Continuation withdrawn`.
Never resend a recorded input.

## Verification

- Check streamed addresses, code, tables, quoted examples and links during a
  first send. Compare a retired link with a verified approval. Select text
  across a link without opening it.
- Return from chat and file links to the original draft, position and focus.
- Open a result before its cover loads and after preview failure. Compare
  missing covers, failed media and denied access in the same frame.
- Check collapsed work with no extra results, a single file, images and
  mixed results. Compare the sheet with the final answer.
- Select text in a recap, navigate its header and share one card independently.
- Check loading and pinned sheet actions with large text in a short window.
  On Android, show the same request twice. Open the second summary or its
  `Details` button. Dismiss without deciding and return keyboard focus to
  that control. Repeat with touch and with the opening card removed during
  review. Keep the sheet open through removal and leave the other copy
  unfocused on close.
- Compare an unconfirmed decision with a failed browser input follow-up.
  Only the missing message can be retried without another review.
