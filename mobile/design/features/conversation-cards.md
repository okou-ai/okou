# Conversation cards

## Links and trusted actions

Render inline links in `link` blue at the surrounding text size without an
underline, with focus outlines and native text-link interaction. Recognize
Markdown links and bare `http(s)` URLs or trusted platform relative paths
outside code blocks and inline code spans, respecting CJK/Unicode delimiters
and trimming trailing prose punctuation without stripping signature characters.

In user messages and notes below quotes, link bare addresses in place while
keeping original prose and punctuation visible. A saved reference name that
looks like a URL or Markdown remains a literal label; only its
[bound item](conversation.md#structured-feedback-and-inline-references) can
open. Keep quoted excerpts, invalid actions, share selection, and snapshot
previews free of active links. Long press selects text.

- **Streaming bare URLs:** On Android, hold a bare URL at the active stream tail
  as plain text until a clear boundary arrives (whitespace, unmatched closing
  delimiter, table pipe, supported inline HTML tag, or finalized persistence)
  while promoting closed Markdown links and closed emphasis wrappers
  immediately. On iOS, Markdown links parse directly while streaming; unclosed
  `html-preview` fences render the `96`-unit placeholder and trusted streaming
  elicitation links render a non-interactive `Loading request…` (`file-text`)
  placeholder card while deferring form parsing and resolution, whereas
  mail-batch and one-run Gmail attachment links stay unpromoted until settled.
- **Chat & message links:** On Android, render inline chat links as transparent
  `OnSurface` inline chips with a `16dp` `message-circle` icon and `4dp` gap,
  wrapping naturally, jumping to the target chat, run, or message anchor, and
  restoring draft/anchor/focus on return (case-insensitive chat IDs; explain
  unavailable targets in the source). On iOS, render inline chat links as
  ordinary `link`-colored Markdown text links, routing chat and run anchors
  in-app (presenting `Unable to open chat` when unavailable). Keep
  remote-device approval and Gmail attachment picker/trigger links out of plain
  chat-jump routing.
- **Legacy Desktop Shell links:** Keep these inert, including in tables.
  On iOS show the original label or bare address as text. On Android a
  standalone request shows `Action unavailable`. Neither opens a browser.
- **External & provisional links:** External URLs and valid platform links
  without a native card use
  [External links](../shared/layout-and-navigation.md#external-links). During a
  new chat's unconfirmed first send, render links whose handlers depend on a
  confirmed chat as plain text while keeping independent previews and mail
  review active; linked images still open in the gallery if their outer link is
  unavailable.
- **Tables & invalid action links:** Inside Markdown tables, keep bare artifact
  and valid action links inline (on Android, invalid actions render as plain
  text; on iOS, table links remain ordinary Markdown links). Outside tables,
  Android renders malformed, retired, cross-chat, or cross-member action URLs as
  a read-only `Action unavailable` card using the shared summary/action card
  container, omitting empty wrapper punctuation or quote borders around
  standalone cards. On iOS, invalid, cross-chat, or cross-member permission
  links render a read-only `Permission request unavailable` card
  (`shield-alert`); invalid, retired, or cross-chat connector action links
  (`link` icon) and invalid or cross-chat elicitations (`circle-alert`) render
  read-only `Action unavailable`; ineligible or read-failed plan-upgrade cards
  (`coins`) render an interactive `Action unavailable` card that still opens the
  `Workspace plan` sheet; malformed or cross-chat Cloud Browser
  authorization URLs render as `Cloud Browser` cards failing
  validation (`Check request status`); and other unrecognized or cross-chat
  action URLs fall back to ordinary Markdown links without stripping surrounding
  punctuation or quote borders.
- **Artifacts in replies:** Keep artifact cards in reading order (including
  previewable inline links inside tables in the
  [reply preview sequence](artifacts.md#continuous-browsing)). Retain artifacts
  from collapsed earlier replies in the shared
  [collapsed-work deliverables](conversation.md#run-activity-and-turn-summaries)
  presentation unless the latest reply already shows the same artifact.
- **Android focus & selection color:** A focused URL uses a `2dp` outline and
  the surrounding text color inside the outline. URLs and quoted text retain
  their colors when a selection starts, expands or clears. A long press or
  a selection dragged across a link must leave the link unopened.

## Conversation resource cards

Within one reply, leave `8` units between adjacent cards and `12` between a
card and text (applying the same spacing across Markdown content, collapsed-work
deliverables, and Android saved workflow cards).

Artifact, mail draft, and preview cards share the platform card surface
(borderless `CardFill` on Android; `Card` with `0.5pt` `Border` hairline on
iOS) with `16`-unit corners and `0` elevation (full reply width for mail and
action/preview cards; `400`-unit max width for [Result cards](#result-cards)).

- **Android:**
  - **Open target:** When the entire card opens, all four corners follow the
    card (`16dp` ripple and `2dp` focus outline). When a header opens above a
    workflow recap or a [mail retry row](mail-review.md#gmail-read-timeouts),
    round only the top two corners of the target, ripple, and focus outline to
    `16dp` so the lower edge meets the body squarely while keeping the outer
    card rounded on all sides and the body outside the open action.
  - **Header & status roles:** `>= 48dp` tall, `16dp` horizontal / `12dp`
    vertical padding, `10dp` leading-glyph gap / `12dp` trailing gap, `16dp`
    leading glyph or `40 × 40dp` provider tile (`27%` corners on `FieldFill`),
    wrapping `Callout` (`16sp`) Medium title, `2dp` gap to wrapping `bodyMedium`
    (`15sp`) supporting text, trailing `16dp` `chevron-right` (in-app) or
    `arrow-up-right` (browser) in `OnSurfaceVariant`. Uses `OnSurfaceVariant`
    for supporting text, stopped states, and temporary read failures; `Primary`
    for live status; `Error` for actionable account/auth issues and confirmed
    email bounces (`Bounced`).
  - **Cold-start cached history:** Until workspace card models settle, reserve
    standalone mail cards and pre-model action cards with the `250ms` skeleton
    (no open action), while Cloud Browser session cards render their summary
    card immediately (`Loading browser details…`, no open action).
- **iOS:** Uses `Card` with `0.5pt` `Border` hairline (`16pt` corners) with
  leading icon, title, supporting subtitle/status line, and trailing disclosure
  chevron or link indicator.

### Result cards

Draw every result a reply names with the shared result card, media tile, and
image stack layouts, both for files the user attached and for files Okou made,
and reuse the same cards and image stacks inside the shared
[collapsed-work Deliverables rail and sheet](conversation.md#run-activity-and-turn-summaries).

- **Covered results:** Up to `400` units wide, a website, slides, a PDF, or a
  document places its heading (icon, title, and one supporting line naming the
  kind, format, and size, such as `Slides · PPTX · 2.3 MB`; a website shows its
  address instead, `Website · lumina.okou.app`, unless the title already is that
  address) over a `16:9` cover separated by a `0.5`-unit top hairline. Take the
  shape from the link itself so row height never changes when a preview arrives.
- **Cover states:** Draw the preview cover (server-provided on both platforms,
  plus local off-screen `1280 × 720` website snapshots and Quick Look PDF/deck
  thumbnails on iOS when needed). Show the loading ground while loading, the
  kind's glyph when there is no preview, and a retry action when the preview
  failed. Opening the result never depends on the cover.
- **Other files:** A spreadsheet, data file, archive, database, audio, or text
  file uses the compact card without a cover (up to `400` units wide).
- **Pictures and videos:** Use the fixed `200 × 180` tile that fits the whole
  picture on a neutral ground. Loading keeps that size with the loading shimmer
  and kind glyph; failure keeps that size with the centered kind placeholder
  glyph and tapping still opens the viewer on both platforms (with iOS
  additionally offering `Retry preview` via long-press). Consecutive pictures
  form an image stack.
- **Collapsed-work Deliverables rail & sheet:** When collapsed earlier replies
  in a turn contain artifacts absent from the final answer: `0` renders nothing,
  `1` renders the standard inline result card, and `2+` show a
  `Deliverables (N)` + `View all` header (opening the `Deliverables` list sheet)
  above either one shared image stack (when all remaining items are plain
  images) or a horizontal rail of `220`-wide compact result cards (when mixed or
  non-image).

### Workflow recaps

Currently implemented on Android. Show saved workflows and the final
confirmation together under one reply header, after the expandable work
history. Keep the cards visible when history is collapsed. Within one run, a
later save of the same workflow replaces its previous recap, including across
follow-up prompts. Keep other workflows, unidentified recaps, and earlier runs
intact.

- Use the resource card surface. Only the header opens the workflow, using the
  same detail and Back behavior as a workflow trigger. Back restores the
  reading position; restore focus to the header only for keyboard or D-pad
  navigation. Show a workflow symbol, the saved title, and, when different, the
  short name in monospace. Omit the chevron and action when the workflow is
  unavailable or unidentified and in share selection and review.
- Apply [reply action spacing](conversation.md#reply-actions) to the last
  visible block. A recap counts as a framed card. When a user selects text
  inside a card, [Quote and Fork](conversation.md#selection-quote-and-fork)
  target that saved message. Keep selection or keyboard focus on the same card
  when another card or confirmation arrives, including when a new save replaces
  the first card in the reply. If a user taps an attachment as it moves below
  the reply, open the preview at the tapped item in the original gallery.
- Show each connector once in a wrapping row of read-only labels using the
  public catalog name when already available (otherwise a readable name such as
  `GitHub`), reusing the same name on each step and in share previews without
  loading the catalog for a recap.
- Number steps in `bodyMedium` with `OnSurfaceVariant` text; use
  `OnSurfaceVariant` for the workflow symbol, `OnSurface` for step titles, and
  `OnSurfaceVariant` for optional `bodyMedium` descriptions, following
  [recap typography](../shared/foundations.md#registered-typography-exceptions)
  and [read-only label colors](../shared/foundations.md#color-exceptions).
  Separate distinct outputs with a divider and show each with a check mark;
  wrap long labels and descriptions at narrow widths and large font sizes.
- Find and Copy use readable saved text (including steps and outputs), omitting
  diagrams and internal identifiers. Copy reply includes cards and confirmation
  in order; Share reply includes these results with their prompt. In Share
  conversation, each card and the confirmation can be selected separately while
  keeping the current reply in view and restoring reading position on exit. A
  follow-up can still run while an earlier answer is shared. User examples and
  incomplete or invalid summaries keep ordinary message formatting.

## Conversation action cards

A request in a reply is a summary card: a `16`-unit glyph, the title, and one
supporting line of `status · subject` that ends with an ellipsis so the
transcript keeps its height while a status changes. The whole card is one
target with a disclosure chevron opening the shared approval sheet; it decides
nothing itself. The few cards that stay inline (a confirmation without fields,
a single required choice, one-run Gmail attachments, failure recovery, and on
Android Options previews, Gmail workflow triggers, and Gmail attachment
pickers) use the shared inline action card.

- **Approval sheet:** Group facts in inset sections: the status row with the
  glyph and color of its tone, then key-value detail rows, then the full reason
  or form controls. Pin actions below scrolling content—the confirming action
  primary/filled and last, secondary actions tonal on Android and outline on
  iOS—sharing one row when labels
  fit and stacking full width otherwise. Closing via header button, Back, or
  swipe never answers the request (blocking close only while an account
  selection is saving).
- **Deterministic follow-up contract:** Every action-card follow-up belongs to
  one request in one chat (a later message with identical text starts a
  separate request) and submits under a deterministic event identity so
  user-initiated retries deduplicate cleanly. Recognize recorded chat-history
  outcomes (sent/continued, rejected, or revoked/withdrawn—rendered as
  `Follow-up sent`, `Follow-up rejected`, `Follow-up revoked` on Android, and
  per-card continuation labels such as `Chat continued`, `Continuation
  rejected`, `Continuation withdrawn`, or `<outcome> · Chat continued` on iOS)
  passively without background receipt polling or automatic post-failure retry
  loops. When a follow-up fails, end the local attempt, report the failure,
  preserve any confirmed grant, and keep continuation available for explicit
  retry.
- **Android sheet coordination & status semantics:**
  - **One sheet at a time:** Requests with a draft of their own (Cloud Browser
    input, forms, banking accounts, permission batches) keep the exclusive lock
    shared with connector and mail reconnects. Keep live status active if the
    card scrolls offscreen; leaving the chat closes the sheet and discards
    unsent form drafts while submitted writes and verifications may still
    settle.
  - **Loading & status semantics:** Summary/approval cards keep their fixed
    summary-card height immediately while disabled during first uncached reads
    (`Loading request…` or `Checking request…`, using the `250ms` skeleton only
    before workspace card models settle on cold start). Inline action cards
    (mail, Options, inline/member elicitations, Gmail workflow triggers, and
    failure recovery) stay blank until `250ms` then show a skeleton bar with a
    localized accessibility label; refreshes keep usable details visible. Use
    `OnSurfaceVariant` for descriptions, read failures, and
    pending/expired/stale statuses, and `Error` for write failures/rejections
    and actionable account errors.
    Browser launch failures show `Couldn’t open a browser.` in the conversation
    Snackbar without altering card height or status.
  - **Input status for Options and non-member questions:** Check unanswered
    requests on activation and realtime resync; duplicate cards share one
    [bounded read](../shared/state-and-feedback.md#automatic-retries). Stop
    retrying when the last card or panel leaves, submission starts, or a
    receipt settles the request. On retry exhaustion keep choices/drafts and
    announce `Couldn’t check this request. You can still submit.`; on access
    denial or missing request cancel checks, dismiss the panel, discard draft,
    and show `Action unavailable` until access is confirmed or a receipt
    settles.
- **iOS sheet behavior:** Each card presents its shared approval sheet in a
  native modal sheet with an inline navigation bar and close button, gating
  chat-continuation sends on the account's one-time `Share with AI services`
  consent check and refreshing status on scene activation.

## Cloud Browser session preview

Promote trusted Cloud Browser session links (bare or Markdown, outside tables;
restricted to the current chat on Android, while iOS promotes any trusted
session link on the configured web origin) into a native card that refreshes on
foreground return and realtime updates.

- **Android:** Renders a summary card (`480dp` max width, `globe` glyph)
  with the live page screenshot under its heading in a fixed `16:10` frame (a
  session without a screenshot shows the heading alone). Supporting line names
  the state: `Live · Open viewer`, `Stopped`, `Authorization required`,
  `Loading browser details…`, or `Couldn’t load browser details.` (no manual
  retry button). Keeps the current screenshot visible while its replacement
  loads. Each newly loaded screenshot fades in over `150ms` (`press` ease-out)
  within the fixed frame. Cached screenshots appear immediately, as do all
  screenshots when motion is reduced. Refreshing the same image does not
  replay the fade. If a screenshot link expires while the card refreshes,
  the picture loads from the renewed link without reopening the chat.
  A missing or failed screenshot does not change session status.
  Refreshes mounted cards on foreground return (including from
  the authenticated in-app WebView), session updates, and realtime resync
  without acquiring a viewer, extending leases, or resuming runs. Tapping opens
  the trusted first-party Okou web link in the
  [authenticated in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  when supported, falling back to Custom Tabs (`Couldn’t open a browser.` on
  launch failure).
- **iOS:** Renders a `Cloud Browser` (`globe`) summary card (no inline
  screenshot; statuses include `Live · Open viewer`, `Stopped · Resume`,
  `Authorization required`, `Session unavailable`, `Loading session…`,
  `Updating browser…`, `Check browser status`) that opens the shared approval
  sheet showing status, session name, idle lease expiry, and an `Open on Web`
  link row. Footer actions provide `Extend lease` and `Open live view` (opening
  the live viewer URL in an in-app Safari view and refreshing on return) when
  active, `Resume browser` when stopped, or `Check status` otherwise.

## Remote device access

Show trusted current-chat remote-device requests as a
[summary card](#conversation-action-cards) with the device name (or device and
permission counts for batches). Its approval sheet lists requested service
scopes (`Run commands`, `Access files`, `Forward any reachable TCP port`,
`Remote desktop`, `Resources`, or the unified Mac access summary), the full
reason, and the policy-allowed `Access duration` / `Allow for` choices
(`1 hour`, `24 hours`, `7 days`, `14 days`, `30 days`, `Always`), refreshing on
foreground return and device policy updates and restoring approval controls if
a timed grant expires or a denied policy reopens.

- **Single & batch requests:** Single requests show the device, scope, reason,
  duration selector, and `Allow` / `Cancel` (offering continuation if an active
  grant already exists with no recorded follow-up). Batch requests group items
  by device with each operation, reason, and already-allowed state above the
  shared duration selector and `Allow` / `Cancel` (or `Continue` / `Done`).
- **Android:**
  - Until the directory loads, the card reads `Loading request…` at its final
    height and does not open. When a refresh fails after another outcome, the
    sheet adds `Couldn’t check this request.` under that outcome. When only
    `1 hour` is allowed and selected, omits the duration selector and shows
    `Allow for 1 hour` and `Cancel request`. Keeps `Allowing access…` active
    across
    post-approval refresh until confirmed, then shows `Access allowed` or sends
    the optional follow-up (offering `Continue` when granted without a recorded
    follow-up). Batch sheets are held by the single-overlay host and return
    focus to the card on close.
  - **Offline computers (Android-only):** Treats an owned computer as offline
    only if it has at least one desktop connection and all connections are
    confirmed offline. Keeps device, scope, reason, and duration visible; shows
    a disabled `Offline` action for single requests; keeps batch sheets open to
    review while marking affected permissions `Offline` and disabling the
    entire grant (even in an already open panel), restoring eligible actions in
    place when reconnected. Shared computers, computers without a desktop
    connection, and unknown/failed presence checks keep ordinary rules.
  - Shows `Action unavailable` for missing devices, denied/unsupported scopes,
    mismatched connection vs. per-service vs. unified Mac policies, invalid
    parameters, or retired Computer Use links (kept
    inert everywhere without opening a browser).
- **iOS:**
  - Displays the `Remote device access` (`monitor`) summary card opening the
    shared approval sheet with `Allow for` duration picker (`"Allow across your
    chats."`), `Cancel` and `Allow`, `Continue task` when granted with a
    pending follow-up, `Retry` on read failure, and `"This device is
    unavailable."` when unavailable (status copy uses `Device access granted`,
    `Chat continued`, `Continuation rejected`, `Continuation withdrawn`). Does
    not separately detect confirmed-offline owned computers to render an
    `Offline` button state.

## Connector and permission requests

Both platforms support builtin and custom connector connect/reconnect cards,
member-wide access approvals, and single and batch firewall permission cards
with duration selection (`1 hour`, `24 hours`, `7 days`, `Always`), partial
progress tracking, foreground/policy refresh, and explicit continuation.

- **Builtin & custom connect/reconnect cards:** Name the connector, account,
  and next action (`Connect account`, `Reconnect`, `Continue`, adding
  `Reconnect required` when unhealthy). A healthy default account (or connected
  managed integration) continues directly or shows `Connected` when no
  follow-up exists; unhealthy accounts open the connector authorization flow
  (supporting OAuth, automatic, manual with protected secret entry, and
  no-sign-in modes; unsupported integration-managed reconnects render as
  `Action unavailable`).
- **Member-wide access:** The approval sheet names the service and account and
  explains the workspace scope under the duration selector until confirmed or
  recorded, offering `Continue` if the current policy already allows the
  account.
- **Single & batch firewall permissions:** The card shows the connector and
  permission (or service and permission counts for a batch); the sheet displays
  optional method, path, reason, explicit decisions, and duration selection
  (omitted on deny requests), retaining confirmed groups across partial-save
  retries and requiring renewed review if a timed grant expires.
- **Android specifics:**
  - Reopens a pending authorization panel on tap even when a refresh sees a
    healthy default; rechecks targets after verification, on `Continue`, and on
    message retry (requiring a fresh check after the action and re-reading if
    another change arrives, continuing only with the same healthy account or
    managed integration, disabling the action on check failure, and keeping
    confirmed first sends with their original chat across navigation). Closing
    without verification rechecks any default seen during auth. On confirmed
    access loss, remove account details and form fields immediately, even during
    submission. Keep only the controls needed to finish or cancel a pending
    verification. Consume an existing provider result without starting another
    authorization. Restoring access requires a fresh user action to continue.
    Observing a different default shows the new account
    and waits for user action; tapping `Connect` only opens the panel; explicit
    reconnects stay bound to the requested account. Manual secret fields clear
    in memory on dismissal.
  - **Single and batch firewall permissions**
    - When a change is needed, the button matches the request (`Allow` or
      `Deny` for a single permission, `Allow` for a batch). Confirmation saves
      only outstanding changes. If the request includes a follow-up, that
      same tap sends it once all requested decisions are in effect.
    - If all decisions already match and a follow-up is requested, tapping
      `Continue` sends the message without changing permissions.
    - Without a follow-up, no message is sent. A successful save shows
      `Request saved` while all decisions match. An already satisfied request
      shows `Already allowed` or `Already denied` with `Done`.
    - If policy changes during a save, recheck permissions before sending.
      After a failed send, `Continue` rechecks permissions and retries only
      the message if all decisions still match. In either case, a failed
      check blocks sending. If a previously satisfied decision no longer
      matches after revocation or expiry, require fresh review.
    - Disable confirmation during policy refreshes. If a target connector
      disappears, close the sheet and show `Action unavailable`. Preserve
      recorded message outcomes across chat switches even when a card is
      temporarily unavailable.
    - Any malformed entry makes the whole batch `Action unavailable`. Use the
      `244dp` anchored duration menu, stacking the selected value below the
      label in narrow or large-text layouts. Keep duration editable until the
      first group saves and show local expiry for active grants.
- **iOS specifics:**
  - Uses the shared summary card (`Permissions requested`, `shield-check`,
    `N services · M permissions` for batches with card status lines such as
    `Checking permissions…`, `Saving permissions…`, `Continuing chat…`,
    `Permissions allowed · Continue chat`, `Permissions allowed · Chat
    continued`, `Permission request unavailable`, and `Check permission status`;
    `shield-check` with title `<connector> permissions` and subtitle `Allow
    <permission>` / `Deny <permission>` for single firewall permission cards;
    `link` icon with connector title for single connect/reconnect cards) opening
    the approval sheet (showing batch status banners `Permissions allowed · Your
    chat has continued.`, `Permissions allowed · Chat not continued`, and
    destructive error rows) and browser OAuth in the user's default external
    browser (or supported native provider apps) for connector authorization
    flows.

## Personal banking access

Where the banking card is available, start with no accounts checked when
there is no active grant. Disable `Allow selected accounts` until the user
selects at least one healthy account. Saving access leaves the chat unchanged.
Only tapping `Continue` sends the follow-up for a matching active grant.

- **Android:**
  - **Google Play billing/finance suppression:** In Google Play installs, keep
    valid bank access links inline, preserving label and destination and
    opening normally without an account sheet (invalid or cross-chat requests
    remain unavailable). The card and sheet below apply to the website APK and
    debug builds.
  - Shows `Banking access` as a
    [summary card](#conversation-action-cards) with current state and requested
    purpose (unavailable if disabled, malformed, or cross-chat). The sheet
    repeats the purpose verbatim with `Read-only access · Automation runs off`.
  - `Connect bank account` opens Mastercard Data Connect in Custom Tabs (never
    embedding credentials), refreshing status on return (`Waiting for bank
    connection to finish…` while pending; `Connect bank account` stays usable to
    restart abandoned visits; healthy accounts remain selectable while another
    institution needs repair).
  - With accounts to manage, the card opens the approval sheet directly listing
    repair notices, healthy account checkmark rows, and the duration selector
    (`1 hour`, `24 hours`, `7 days` default, `30 days`). `Change` prefills
    healthy accounts only while the current grant is unexpired, keeping
    user edits across refreshes while dropping
    removed accounts and leaving newly added accounts unchecked.
  - `Allow selected accounts` confirms active count and local expiry; `Revoke
    access` uses destructive confirmation and clears prefilled selections.
    Failed writes
    keep drafts editable with no secondary re-read lock.
    When banking access changes or the chat resyncs, keep the summary visible.
    Disable `Continue` until the latest status confirms matching access.
    Disable `Revoke access` in the sheet and any open confirmation until the
    latest status verifies the grant, including after a failed check. The user
    can still cancel. If the grant changes, close the old confirmation and
    require a new one. An unchanged grant still needs an explicit click.
    A change during a send refreshes access when the send finishes, even if
    it failed. Revocation returns the open review to account selection.
    Expired grants return to account selection on refresh or before actions.
- **iOS:**
  - Ships without App Store suppression as a `Banking access` (`building-2`)
    summary card opening the approval sheet with `Purpose`, `Needs repair`
    institution rows (`Repair` launches a fix session in Safari view),
    `Accounts` multi-select rows, `Duration` picker (`1 hour`, `24 hours`, `7
    days` default, `30 days`), and a `View on Web` link row.
  - Prefills only healthy accounts covered by an active grant. When no
    healthy accounts exist, `Connect bank account` opens Mastercard Data
    Connect in an in-app Safari view. Once matching access is confirmed,
    the account list becomes read-only, the duration picker disappears,
    and the sheet offers destructive `Revoke` alongside `Continue`.

## Cloud Browser input requests

Show the request title and state on a
[summary card](#conversation-action-cards) displaying the website origin and
reason. Applying writes values directly into the live browser page controls
without submitting the site form or echoing secrets into chat, refreshing on
foreground return and distinguishing pending, applying, succeeded/applied,
cancelled, stale/page-changed, uncertain, expired, and unavailable states.

- **Android:** While input is wanted, opens a
  [mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  with website origin, reason, and pinned `Cancel request` / `Fill & return`
  footer (in other states opens the approval sheet with those facts). Populates
  live page
  controls including text, numbers (normalizing leading decimal points), native
  date/time pickers + text, selects, radios, checkboxes respecting disabled
  options, range, color presets (`24dp` `Outline` circles inside `48dp` targets
  with high-contrast `18dp` checkmarks synced with hex input), and **file
  pickers** supporting Keep / Choose files / Clear with accepted types and size
  limits. If any selected file is not from an external provider, show the
  file error and keep the previous selection. Protects password/OTP entry
  with secure window policy, temporary reveal toggle, and in-memory clearing
  on close. Surfaces validation errors beside fields (or offers rechecking
  after site rejection), offers `Check
  status` while `Applying` runs, and offers `Continue` for any missing
  follow-up.
- **iOS:** Opens the approval sheet titled with the request (`Browser input`
  fallback) running a live page preflight check on open (`Checking browser
  page…`, warning if the page changed), supporting text, secure password fields,
  OTP, username/email, number, checkbox toggle, single/multi select, radio,
  range, and color text inputs with `Cancel` and `Fill & return` plus `Open on
  Web`. File-upload fields are not filled natively on iOS: the sheet displays
  `"File inputs can be completed by opening this request on Web."` and replaces
  `Cancel` and `Fill & return` with `Done` when a request includes a file field.

## MCP form elicitation requests

Show the supplied title (if any), source, and message. Member cards load the
signed-in user's form automatically on activation, foreground return, and
realtime resync (duplicate cards share the read; a known transcript receipt
skips it; expired or mismatched requests show `Action unavailable`).

- **Tool grants:** Show the connector and tool name, workspace scope, and
  duration selector immediately (`Allow “<action>” in <app>?`), never
  displaying raw arguments or account IDs, enabling `Allow and continue` and
  `Don't allow` only after the saved target matches (only an explicit grant
  runs native reverification).
- **Service confirmations** take their question, context, and choices from
  the authenticated response and never grant tool access.
- **Google approvals** use direct actions for verified Gmail requests and
  other Google Workspace requests when enabled. Keep ordinary form controls
  for other questions.
  - Show the Gmail logo beside a short question such as `Allow Okou to read
    this thread?` and a wrapping `Gmail · account` line. For a single read,
    keep the subject and external sender warning visible. For a complete
    search list, show the external result count and let people expand every
    subject as plain text. Keep custom prompts, recipients, policy warnings
    and incomplete lists visible.
  - Place `Decline`, `Always` with a down chevron and `Allow once` on one
    row when they fit. Stack them when space or text size requires it.
    Show `Always` only for persistent choices. List exactly the offered
    scopes, distinguishing an email from all conversations, reading drafts
    from sending them, and selected recipients from any recipient. Preserve
    unfamiliar labels.
  - Expanding details or opening the menu never grants access. Choosing a
    scope, allowing once or declining submits only that decision.
- **Saved-decision recovery:** Save the member's decision before reporting it
  in chat, keeping internal commands hidden; if chat delivery fails, offer
  `Tell Okou I approved` or `Tell Okou I declined` to send the saved decision
  without answering again.
- **Form controls & separated chat questions:**
  - **No fields:** Inline card with `Submit` and decline/cancel actions.
  - **Single required choice (`<= 4` options):** Inline choice rows on the
    card (Android disables `Submit` until answered; iOS keeps `Submit` enabled
    and validates inline with `"This field is required."` on tap).
  - **Larger forms:** [Summary card](#conversation-action-cards) opening the
    form sheet (`Submit` + decline/cancel or `Skip`).
  - **Non-member chat questions:** Eligible chat questions send structured
    question-and-answer replies with plain-text fallback (showing muted
    questions over medium-weight answers in the user bubble).

### Platform differences (MCP form elicitation requests)

- **Android:**
  - On Gmail and other Google Workspace approvals, keep the summary visible
    and show progress on the selected button through the first chat send.
    If delivery fails or another device saved the decision without a chat
    receipt, replace the choices with the saved-decision action. Show
    `Sending…` on that button while sending and remove it on receipt.
  - Shows the `250ms` delayed skeleton during loading on inline and
    member-confirmation cards (multi-field form summary cards keep their fixed
    summary height immediately while disabled with `Checking request…`), and
    `OnSurfaceVariant` `Couldn’t load this request.` with no manual retry button
    after bounded read failure. Uses native date and date-time pickers (applying device
    time-zone offsets) in the
    [mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
    (`Decline to answer` / `Submit`, with `Cancel request` below; `Decline` on
    no-field cards; `Response submitted`, `Follow-up rejected`, or `Follow-up
    revoked` on settlement; preserving drafts on write failure; applying the
    [shared input status rules](#conversation-action-cards) to non-member
    questions).
  - **Write-in answers (Android-only):** When interactive chat forms are
    enabled for the workspace, ordinary chat questions add a labeled
    single-line text field below radios, dropdown, or checkboxes (excluded on
    member/tool confirmations and Google/provider forms). For single choice,
    nonblank text clears the preset and picking a preset clears text; for
    multiple choice, appends one trimmed distinct answer (resolving exact
    option labels and enforcing limits). Ignores blank input, retains input
    after failed send, and restores empty write-in alongside choices if access
    recovers.
  - **Optional `Clear` & `Skip all`:** Offers `Clear` below a
    selected radio group or dropdown to clear only that answer. When all
    questions are optional and the form is valid with no answers, replaces
    `Submit` with `Skip all` (reserving space for both labels; `Skip all`
    declines without sending values; `Submit` sends only provided answers;
    receipt shows `Skipped` for unanswered items). Sheet `Cancel` closes
    without deciding; pending sheet submissions keep card button labels
    unchanged and show progress in the status row.
- **iOS:**
  - Surfaces the latest unanswered chat question independently of collapsed
    work history and render window, hiding it once its receipt is confirmed.
    Uses `Skip` as the alternative action on chat questions (`Decline to
    answer` and `Cancel request` on non-question forms), `Clear selection` on
    optional single-choice fields, and formatted text inputs (`YYYY-MM-DD`,
    `YYYY-MM-DDTHH:MM:SSZ`, email, URL) rather than native date pickers. Shows
    a `Check status` button on unconfirmed or failed status reads. Write-in
    answers and `Skip all` are currently Android-only.

## Options preview and confirmation

Currently implemented on Android. When interactive chat forms are enabled for
the workspace, a valid top-level `okou-options` fenced block in an assistant
reply uses the same Options card. Keep an unfinished block hidden while
streaming, including in Copy reply and conversation Find. Disabled, malformed,
and nested examples retain ordinary code behavior.

For these inline cards, Copy reply, conversation Find, and the local Share
preview use the title, visible choice label, active preview text, and optional
note in reading order (keeping visible URLs and link labels without hidden
destinations; omitting JSON, internal identifiers, and inactive previews;
omitting text while showing a cached placeholder or unavailable card). Each
occurrence keeps its own selection; a delayed prompt must not restore a
rejected/revoked choice; returning to Find after changing a choice refreshes
matches; empty copy leaves the clipboard intact with a copy error; Share stays
read-only and text operations never activate a card.

Show trusted current-chat options payloads in an
[action card](#conversation-action-cards) (rendering malformed, oversized, or
cross-chat links outside tables as `Action unavailable`, while keeping valid
table links inline):

- **Option switcher (multiple options):** Show the active option label in the
  shared outlined selection field below the title, opening an
  [adaptive single-choice panel](../shared/components.md#switches-and-single-choices)
  through the single-overlay host with two-line radio rows displaying each
  option’s label and optional description (auto-closing and returning focus on
  selection or settlement).
- **Preview & note:** Render the active option’s Markdown inside a `FieldFill`
  surface (`8dp` corners, `12dp` padding, `320dp` max height with vertical
  scroll resetting on option switch) with raw HTML kept literal
  and nested action/artifact/HTML-preview cards disabled. Highlight non-blank
  `{{template variable}}` spans outside code with `TertiaryContainer` /
  `OnTertiaryContainer` (`Medium` weight; see
  [color exceptions](../shared/foundations.md#color-exceptions)), followed by
  any optional note in `bodySmall` `OnSurfaceVariant`.
- **Actions, prefill, and reconciliation:** While checking uncached input
  status, keep the preview visible with the `250ms` footer skeleton and apply
  the [shared input status rules](#conversation-action-cards). Pending cards
  show the primary filled confirm button first and optional secondary tonal
  prefill button second (`8dp` wrapping gaps); prefill substitutes the active
  option label into the template and inserts/focuses the composer without
  auto-sending. Confirming submits a deterministic selection message keyed to
  the request. Settled cards lock controls and pair the submitted label (or
  `Selection submitted`) with a
  [decorative check](../shared/foundations.md#color-exceptions) in a polite
  live region. Rejected and revoked receipts use shared follow-up notes; failed
  writes show an `Error` live-region note and keep the chosen option ready for
  retry.
- **Confirmation message:** Show the original title above the selected label
  using the question-and-answer bubble while keeping callback metadata hidden.
  Copy, Find, and Share use the visible title and answer. Reopening restores
  the confirmed preview from Web or Android receipts (including older
  text-only receipts) while preserving any visible text that does not match its
  adjacent receipt.

## Gmail workflow triggers

Currently implemented on Android.

- When Gmail review is enabled in a writable chat, show an inline
  [action card](#conversation-action-cards) for a single trigger link on its
  own line in a top-level paragraph of a completed assistant reply. Exclude
  quoted examples, code, lists, tables, links to other chats, repeated
  requests, and replies that also request one-run attachment access.
- Show the saved workflow and the conditions for incoming mail or the label
  being applied, plus the required email address when specified. Select a sole
  eligible mailbox automatically; for several choices, use wrapping radio rows
  with no initial selection.
- Visible cards recheck on foreground return, realtime resync, Gmail connection
  or account access changes, and workflow changes in this chat. Duplicate cards
  share one [bounded read](../shared/state-and-feedback.md#automatic-retries).
  Keep the current review visible while checking and retain a selection that
  still matches an eligible mailbox, including when a notification reopens
  the current chat. After a temporary refresh failure, keep approval disabled
  until a successful check. Restore the choice only if the same mailbox is
  still eligible. Discard the choice on access loss. A failed check can
  recover automatically.
- Closing an overlay leaves the card alone. Reopening the same chat refreshes
  visible reviews, keeping the timing and attempt limit of any scheduled retry.
  If sign-in, creation or the follow-up is in progress, keep
  the controls disabled until that operation settles. After leaving the chat,
  ignore any late sign-in result.
- Only **Create trigger** or **Connect and create trigger** can authorize
  creation. Use the existing Gmail sign-in flow for a new or expired
  connection. Opening the card, selecting an address, **Cancel**, and leaving
  sign-in unfinished create nothing. If a receipt arrives from another device
  during sign-in, release the authorization slot and ignore a late return from
  that attempt.
- Cancelling Google sign-in returns to the selected account. If sign-in fails
  or times out, show the error and keep that selection for retry. Show a
  specific message when the account does not match or a label is missing. After
  a rejection or conflict, **Review again** reloads the saved request and
  eligible accounts without submitting it.
- After creation, continue the original chat once. Show **Gmail trigger
  created** in place of approval when the chat records the result, including
  after reopening. If only creation succeeded, **Continue** sends just the
  follow-up. If a creation response is lost or its receipt does not match,
  offer **Check status** before any new approval. **Try again** retries a
  failed read. Neither action creates a trigger.

## One-run Gmail attachments

Shipped on both Android and iOS.

- When Gmail attachment review is enabled, show an inline card
  (`Read Gmail attachments?`; iOS includes a leading `paperclip` icon, while
  Android uses an iconless action-card heading) for a single standalone
  one-run Gmail attachment request link in a completed assistant event in the
  current writable chat. Show `From: <sender>`, exact filenames, and the
  next-run
  access limit of 24 hours. Keep examples in quotes, lists, code, and tables
  out of the approval flow.
- Check the event with Okou before enabling consent (on iOS, via
  `Checking request…` / `Submitting…` loading rows; on Android, by showing an
  inline spinner inside the disabled `Allow once and continue` button alongside
  disabled `Cancel`). Only
  an explicit `Allow once and continue` (alongside `Cancel`) can start the
  normal Gmail connector for the indicated account without an intermediate
  sheet. Closing the card, refusing OAuth, an expired attempt, or a mismatched
  account cannot resume.
- When a decision arrives from another device or completes, replace controls on
  the original chat and reply with `Files submitted for one run.` for a
  submission or `This request is closed.` for a rejection or revocation,
  keeping the result across scroll and foreground return. On uncertain or
  unavailable reads, offer `Check status` (explaining size limits such as
  25 MB total or checking chat before retrying).
- The server creates one input in that chat. Never synthesize a composer
  message or repeat a write on an ambiguous response. Keep any attachment
  picker below independent.
- **Android:** Recheck visible reviews and failed reads on foreground return,
  realtime resync, and Gmail connection or account access changes. Duplicate
  cards share one [bounded read](../shared/state-and-feedback.md#automatic-retries).
  Leaving the last card cancels the read. Reopening the same chat keeps
  any scheduled retry on its original timeline. Closing an overlay or
  reopening the chat keeps an approval in progress and its controls disabled.
  Leaving the chat ends any pending sign-in. An unconfirmed submission
  still requires an explicit status check or a recorded outcome, even if a
  notification reopens the chat while the card is visible.

## Gmail attachment picker

Currently implemented on Android. Promote trusted current-chat Gmail attachment
picker links (bare or Markdown, outside tables) in assistant replies to an
[action card](#conversation-action-cards) displaying `Add a Gmail attachment`,
short guidance copy (`Choose a saved file. Review it in chat before sending.`),
and a primary filled `Choose file` button:

- Cross-thread, malformed, query-bearing, untrusted-origin, and user-message
  variants stay out of native picker promotion, and attachment picker links
  never misroute as plain chat-jump links (keeping normal chat, message, and
  run anchor links unaffected).
- Tapping `Choose file` launches the active chat composer’s native multi-file
  document picker (matching the composer’s `Choose Files` attachment flow). Disable
  `Choose file` when composer attachment picking is unavailable (share mode,
  reply share sheet, provisional/unconfirmed or read-only state, unloaded draft
  state, missing attachment service, or an active picker/camera session).

## Cloud Browser authorization and usage resets

- **Cloud Browser authorization:** Verify against the source chat before
  enabling approval, refreshing on foreground return and realtime catch-up, and
  offering explicit continuation if already approved without a recorded
  follow-up.
  - **Android:** Uses `Allow Cloud Browser` (with in-session `Cancel request`)
    and `Continue` when already approved without a recorded follow-up.
  - **iOS:** Uses `Cloud Browser` (`globe`) summary card opening the approval
    sheet with `Authorize` (and `Continue task` if approved awaiting
    continuation, or `Done` once authorized).
- **Codex usage resets:** Display the linked Codex account's usage windows,
  renewal times, and remaining reset credits (omitting the account identity row
  when both name and email are unavailable rather than exposing a UUID;
  explaining unavailability for non-Codex or reconnect-needed accounts),
  performing an idempotent reset and refreshing the account immediately while
  keeping the outcome visible.
  - **Android:** Confirms via the shared reset dialog and offers `Check
    original reset` with the link's idempotency key on uncertain outcomes
    (distinguishing already-redeemed requests).
  - **iOS:** Renders a `Reset subscription usage` (`refresh-cw`) summary card
    opening the `Reset usage` approval sheet with provider, account, plan,
    reset credits remaining, current usage meters, `View on Web`, and footer
    actions (`Reset usage`, `Check status` on error, or `Done`), reporting
    `Subscription usage window reset.`, `Nothing to reset right now.`, `No
    reset credits remaining.`, or `This reset link was already redeemed.`.

## Billing and Link Wallet handoffs

- **Android:**
  - **Google Play billing suppression:** In Google Play installs, show plan,
    presentation upgrade, checkout, and wallet links from the agent as ordinary
    links, keeping their text and full destinations in live and reopened chats
    (including relative plan links with query parameters in any order) without
    payment cards, status checks, or continuation controls. The cards below
    apply to the website APK and debug builds.
  - **Workspace plan card:** Displays current plan name, refreshes on billing
    changes or resync (`Couldn’t check the workspace plan.` on read failure),
    and opens plan comparison via
    [Authenticated first-party in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
    (falling back to Custom Tabs) when upgrades are available. Presentation
    paywall upgrade links promote to the same card preserving their destination
    URL and keeping `Compare plans on Web` available on limited free workspaces
    (absent/malformed upgrade links follow standard availability).
  - **Link Wallet cards (consent, spend approval, hosted verification):** Render
    disabled at their final summary-card height (`Loading request…`) before
    first status, open the provider link in Custom Tabs (`Open in Link` for
    fallback/hosted actions), and recheck on return or wallet updates. On
    uncached read error show `Couldn’t check authorization.` while keeping the
    link reachable (disabling `Open in Link` with `Checking request…` while
    refreshing). Distinguish pending from `Approved · Continuing` and require
    explicit `Continue` for post-consent follow-up.
- **iOS:**
  - Ships both cards without App Store suppression using the shared summary
    card and approval sheet pattern.
  - **Workspace plan card:** Renders `Upgrade workspace` (`coins`, or
    interactive `Action unavailable` when ineligible or when the billing check
    fails) opening the `Workspace plan` sheet with current plan, credit balance,
    and `Compare plans on Web` (opening in-app Safari view and refreshing on
    return) or `Retry` on read failure.
  - **Link Wallet cards:** Render `Connect Link Wallet`, `Approve purchase`, or
    `Continue with Link` (`coins`, provider hostname) opening the approval
    sheet with provider, status, explanation, and footer actions (`Connect Link
    Wallet`, `Approve on Link`, or `Continue on provider` opening in-app Safari
    view and refreshing on return; `Continue chat` once wallet connect is
    authorized; `Done` on terminal states).

## Verification

- Verify shared card behaviors on both Android and iOS: table inline link
  preservation, result cards (`16:9` covers, `200 × 180` image tiles, image
  stacks, collapsed-work `Deliverables` rail/sheet), Remote device single and
  batch approvals, connector connect/reconnect and single/batch firewall
  permission reviews, MCP tool grants / Google & Gmail approvals / inline &
  sheet forms / saved-decision callback recovery, one-run Gmail attachments
  (`Allow once and continue` disappearing when approved on Web, returning one
  chat input), Cloud Browser authorization, and Codex usage reset idempotency.
- Check that legacy Desktop Shell links stay inert beside usable links.
  For banking, open a new request with healthy accounts, select one and
  save. Verify that only the selected account is granted and the chat
  continues only after tapping `Continue`.
- Check that a long Gmail address wraps without obscuring the actions. With
  two adjacent requests, expand the subject list and dismiss the scope menu
  without answering. Verify each response matches the displayed scope and
  submits once, including after a failed attempt.
- On Android:
  - Verify that a single or batch firewall confirmation sends a requested
    follow-up once. Check that revocation during a save blocks the message
    and that retrying a failed send leaves valid permissions untouched.
  - Fail chat delivery after a Gmail approval and restore a Google Workspace
    refusal from another device. Verify each card sends the saved decision
    only on tap, never asks for another answer and shows `Response submitted`
    after successful delivery.
  - Verify streaming bare URL boundary holding, `message-circle` inline chat
    chips (chat, run, and message anchors), and universal `Action unavailable`
    fallback cards with wrapper/quote-border stripping; check that workflow
    recap connector names agree across summary and steps
    with and without catalog data; verify the lower edge of the header opens
    the workflow, body stays independent, keyboard focus follows the header,
    card/toolbar gaps and step text selection work beside adjacent cards, and
    Share conversation restores reading position.
  - Verify cold-start placeholders (`250ms` skeleton for mail and pre-model
    action cards, immediate `Loading browser details…` summary card for Cloud
    Browser sessions, and fixed-height `Loading request…`/`Checking request…`
    loading states on approval summary cards), Cloud Browser live `16:10`
    screenshot card statuses and aspect ratio through a replacement fade,
    owned offline computer `Offline` disabling and reconnect recovery,
    exclusive overlay locking across
    connector/form/banking/batch sheets, and Google Play suppression of banking
    and billing/Link Wallet cards vs. website APK/debug card behavior (banking
    starting unchecked + explicit `Continue`, Workspace plan / presentation
    paywall cards, Link Wallet consent continuation).
  - Verify that returning to the foreground recovers a Cloud Browser preview
    after its old link expires and that an already loaded picture stays visible.
  - On the website APK, revoke banking access elsewhere with the review open.
    Hold the status response and verify `Continue` is disabled. Release it
    and verify the card and sheet return to account selection without sending.
    Repeat during a failing follow-up and verify no retry is offered after
    revocation.
  - Open `Revoke banking access?` and replace the grant elsewhere. Hold the
    status response and verify both `Revoke access` buttons are disabled.
    Release it and verify the dialog closes without revoking the replacement.
    Repeat with a failed check and unchanged access. Verify the buttons stay
    disabled until a successful check and only explicit confirmation revokes.
  - In a Cloud Browser form, check that an ineligible file blocks the whole
    selection and that a subsequent valid selection can be applied.
  - Hold a connector submission open and revoke access. Verify that the
    account and fields disappear before the submission completes. Restore
    access, finish verification, and check that the old form stays closed,
    the submission runs once, and no message is sent automatically. For a
    pending Google handoff, check that a successful result is verified and
    that a fallback result cannot start a new browser authorization.
  - Verify MCP write-in answers, optional `Clear` and `Skip all` receipts,
    native date/time pickers, `OnSurfaceVariant` load failure without a manual
    retry button, Options preview/switcher/prefill/receipt reconciliation,
    Gmail workflow triggers (choices, cancellation, callback recovery,
    notification arrival during initial load), Gmail attachment picker, and
    wrapping/reachability across light/dark, compact height, and `320dp` at
    `200%` font scale.
- On iOS:
  - Verify plain `link`-colored inline chat and run links (`Unable to open
    chat` when unavailable), read-only `Permission request unavailable`
    (`shield-alert`) and `Action unavailable` (connector `link`, elicitation
    `circle-alert`) vs. interactive `Action unavailable` plan-upgrade (`coins`)
    vs. `Cloud Browser` (`Check request status`) card fallbacks,
    Cloud Browser session summary card and approval sheet (`Extend lease`,
    `Open live view`, `Resume browser`, `Open on Web`), `Cloud Browser`
    (`Authorize`), `Banking access` availability on App Store builds,
    Cloud Browser input blocking file-upload fields with the
    open-on-Web note, separated chat questions with `Skip` and `Clear
    selection`, formatted date/date-time text inputs, `Workspace plan` (`Compare
    plans on Web`), and Link Wallet (`Connect Link Wallet`, `Approve on Link`,
    `Continue chat`) sheets across light/dark and Accessibility Dynamic Type.
