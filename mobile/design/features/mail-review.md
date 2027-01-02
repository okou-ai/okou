# Mail review

Open trusted draft and batch links in an [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
on Android or an approval sheet on iOS. Opening a review never sends mail.

## Conversation card and link routing

When a [verified chat request](conversation-approvals.md#review-from-a-chat-link)
identifies a pending draft or batch, show its card. Open review on tap.
Only a confirmed send counts as sent. A missing draft, queued send or partial
batch cannot confirm the whole request. See [Continuing the task](conversation-approvals.md#continuing-the-task)
for the distinction between a single send and a batch.

Use [conversation resource cards](conversation-cards.md#conversation-resource-cards)
for standalone links. On Android, links within prose, lists, quotes and
tables stay inline and open the same review on tap. Android’s `Find messages`
matches inline link labels and omits standalone draft and batch URLs.
iOS also promotes links in ordinary prose, leaving code and tables intact.

- A single draft uses the `mail` glyph, subject, recipient summary and status.
  Summarize `To`, falling back to `Cc` or `Bcc`. On iOS a single card shows
  `To` and nonempty `Cc`. Use `Email draft unavailable` when the draft is
  missing. Android removes the open action and chevron from that card.
- A batch uses a provider tile or `mail` for mixed or unknown providers.
  Pair the title with `Review 1 draft` or `Review N drafts` while all are
  drafts. Then show sent, queued and [bounced](#delivery-failures) counts.
  On Android put the email count below the title and keep progress on a
  horizontally scrollable line aligned with the title. Group single-draft
  status with the summary. Keep a timeout retry in its own
  [action row](conversation-cards.md#conversation-action-cards). Wrap long status
  messages and let them scroll within the card, including instructions for
  uncertain outcomes. Show `X of Y sent` and
  `Queued to send` when all are queued. Otherwise show `N queued` for
  queued mail. On iOS let progress wrap under the title and join nonzero `N sent`, `M queued` and `K not sent`
  counts, adding the total when those counts leave messages unaccounted for.
- A confirmed unavailable batch returns to an ordinary link on Android.
  On iOS distinguish `Email batch unavailable` from a failed read with
  `Tap to try again`.
- On first load, Android shows a skeleton that TalkBack announces as
  `Loading email draft…`. iOS shows `Loading email draft…` for a single
  draft and `Loading emails…` for a batch.
- Keep known content during refresh on return and when mail changes.
  A failed read can recover. Hide deleted or inaccessible messages,
  including their subjects, recipients, previews and attachments.

### Gmail read timeouts

A Gmail draft timeout is a [manual retry exception](../shared/state-and-feedback.md#automatic-retries).
Show `Couldn’t load draft`, `Gmail took too long to respond.` and a filled
`Try again` on both the single card and its review. Keep retry separate from
opening the card, below the header on Android and beside it on iOS. Opening
the review preserves the timeout. Only an explicit retry shows
`Loading email draft…`. Disable repeat taps on both surfaces until it settles
and preserve keyboard focus.

For other failures, omit this card action. On iOS show `View details to try
again` and offer a quiet retry in the sheet when recovery is possible.
If a write remains unconfirmed, keep status recovery available on Android
and limit iOS retry to reading. A read retry never repeats a send or discard.

## Single-draft review

Show the recipients, subject, selectable message and available attachments.
Keep sent email read-only. End both views with the [provider link](../shared/layout-and-navigation.md#external-links)
when available (`Open in Gmail` or `Open in Outlook`).

- **Android** shows delivery status first, then inset groups with wrapping
  fields and `Message`. Pair the sender and provider in `From`. Show nonempty
  `To`, `Cc` and `Bcc` fields, then `Subject` and `Status`.
  Use `Sent email` for a sent message. Preserve visible links, lists, quotes
  and table rows in formatted mail. Leave remote images inactive. Open phone
  links in the dialer and leave unsafe links as text. Report failed launches
  in the panel.
- **iOS** uses plain text. The ordinary `Email` sheet groups `To`, optional
  `Cc`, `Subject` and `Status` above `Message`. Reviewed Gmail opens a
  full-height `Draft` sheet (`Email` once sent) with the subject as heading,
  then `From` and nonempty `To`, `Cc` and `Bcc` lines above the message.

### Quoting and images on Android

Offer `Quote` directly after `Copy` in text selection for drafts
and sent messages. Omit Fork. Quoting closes review and focuses a composer
note identifying the email.

Show embedded images up to `280dp` tall. Reserve space while loading.
A slow image shows a skeleton with `Loading image…` as its accessibility
label. On failure, display `Image unavailable` in place and exclude it from
copied and quoted text. A replaced draft must show its own images.

### Attachments

On iOS the ordinary `Email` sheet shows a noninteractive `1 file` or `N files`
count. Reviewed Gmail lists filenames with `File details unavailable` for unknown
name and type. Omit an empty list. Distinguish `Attachment list unavailable.`
from no files and direct users to `Open Gmail to check or download attachments.`

On Android open supported files above the panel using the
[media](media-viewers.md) and [document](document-viewers.md) viewers.
Apply their preview limits. Images offer [Image details](media-viewers.md#image-details).

- Above `512 MiB`, show `File exceeds 512 MiB` in the panel without download,
  save or open actions.
- After download, [save, share or open](sharing.md#artifact-sharing-export-and-access)
  the complete original even if the preview is truncated. Unsupported
  formats stay in the panel with `No preview is available for this file`,
  `Save` and `Open with`. An unavailable file shows `Preview unavailable`
  without either action.
- Leaving cancels preparation. Save only the unchanged attachment to the chosen
  destination; cancellation, access loss, failure, or a changed draft/file
  leaves the destination untouched.

### Send, discard and reconnect

Keep the actions reachable while the message scrolls. Place destructive
`Discard` or reviewed Gmail’s `Move to Trash` before filled `Send`.
Ask `Discard this draft?` for ordinary drafts. Use
[Google approval](#google-approval) for reviewed Gmail. Show
`Sending…`, `Discarding…` or `Deleting…` during the action.

- **Android** uses tonal destructive actions. `Reconnect` opens the connector
  panel and returns to the refreshed draft after successful reconnection.
- **iOS** asks `Send this email?` in a system dialog with the recipients for
  ordinary drafts. For reviewed Gmail, replace the actions inline with the
  same question, `Send` and `Cancel`.
  Stack actions at large text sizes. Cancelling returns to the same draft.
  Closing or changing the message clears confirmation. When reconnection
  is required, show `Reconnect your mail account on the web to send this draft.`

## Batch review

Show each email once in batch order. Fill in subjects, recipients, delivery
progress and selection controls as summaries become available. Preserve
usable rows if others fail. Open a row to see its [full review](#single-draft-review).
Keep known status visible while details load.

### Selection and filters

Only select a verified, idle `Draft` with a connected account, at least one
recipient and no unresolved action. Keep the selection control separate from
opening details. `Select all ready` covers eligible rows across pages.
Preserve selection through paging and filtering. Clear a row’s selection when
it stops qualifying. Recovery requires a fresh choice.

- **Android** shows wrapping `All N`, `Drafts N` and `Sent N` filters with
  full-batch counts. Show up to 20 rows per page with `Previous`, `Page X of Y`
  and `Next`. Use `No drafts left` for an empty Drafts filter and
  `No matching emails` otherwise. Show a tri-state selection row when drafts
  remain outside the Sent filter. Omit checkboxes on sent, deleted and
  unavailable rows. Disable other ineligible checkboxes.
- Open Android details as a [nested panel](../shared/motion.md#adaptive-panel-transitions).
  Back restores the row position and focus. Dismissing the panel returns
  directly to the conversation. A failed summary (`Couldn’t load this draft.`)
  can recover by opening details. Keep unavailable rows under All without
  an open action.
- **iOS** uses a full-height sheet with `All`, `Draft` and `Sent` segments.
  Load 20 rows at a time while scrolling. Offer `Expand all` or `Collapse all`.
  Each `Email details` disclosure opens inline with individual actions.
  Show the provider, sender, recipient fields including nonempty `Cc` and
  `Bcc`, and available attachment filenames.
  Offer retry for a failed summary. For a missing draft show
  `Email draft unavailable. It was sent or deleted elsewhere.`

### Bulk actions

Keep the footer pinned. Enable submission only for an idle, ready selection.
Confirm the reviewed messages in batch order. Show up to three entries and
the remaining count. Cancelling leaves the drafts unsent.

- **Android** offers `Discard` and `Send` or `Send N`. For multiple emails
  explain `Each email will be sent separately.` When the selection includes
  Gmail, check whether review is required before sending. If the check
  fails, close the confirmation without sending. Keep eligible drafts
  selected and show `Couldn’t check whether Gmail review is required. Try again.`
  in the footer. Ask for confirmation again on retry.
- **Android discard** asks `Discard N drafts?` and explains that sent emails
  are unaffected. Identify drafts requiring Google approval to move to Trash.
  Show `Discarding X of Y…` as each draft is processed. Stop on provider
  rate limits or lost authorization.
- **iOS** offers `Send all (N)` or `Send selected (N)` below the outcome
  summary. Confirm `Send this email?` or `Send N emails?` with recipient
  previews and `Each recipient gets their own email.` Discard individual
  drafts in their expanded rows.

### Partial outcomes

Count each email once. Announce sent, queued, discarded, already deleted,
failed, unresolved, unattempted and skipped results separately. Distinguish
`Failed`, `Outcome unknown`, `Rate limited` and `No recipients`. Explain
when to retry. Keep eligible failed, rate-limited or unattempted drafts
selected for retry. Deselect completed and uncertain ones. A later individual
retry leaves the original batch report intact. The iOS summary joins the
nonzero parts of `N sent · M queued · K failed · P check status · Q not sent · R skipped`.

## Google approval

When Google requires permission to display mail, offer `Review access` in the
footer or expanded row. For reviewed sending with Gmail, review selected
emails one at a time. Show the returned prompt, such as
`Allow Okou to send this email via Gmail?`, in place of the footer actions.
Include sender, recipients and subject for a batch. Let the
explanation scroll. Keep the actions in place and disabled while answering.

- Present `Don't allow`, filled `Allow once` and any offered `Always allow…`
  scopes under `More actions`. Android uses tonal destructive denial and
  a labeled menu. iOS uses outlined denial and a labeled `chevron-down`
  menu, capping prompt text at `160pt` and stacking actions in tight widths.
- Declining leaves the draft editable and requires a fresh choice on retry.
  Closing review stops further submissions; reopening within ten minutes in the
  same workspace session restores only remaining eligible selections and
  requires fresh confirmation.
- Keep an approved message visible on return while access holds. On iOS,
  show a send failure reason once above the open sheet’s actions.

## Changed drafts and uncertain outcomes

Apply [write recovery](../shared/state-and-feedback.md#write-results-and-reconciliation)
to individual and batch actions.

- Confirmation covers only the content and recipients reviewed. If they
  change, stop the affected confirmation, show the new version and require
  review again. Skip changed messages awaiting their turn. Disable actions
  while verifying. Do not let a selection from another review repeat a
  pending action.
- Remove inaccessible content and close its prompts and attachment preview.
  Replace an unavailable send preview with `Email draft unavailable`.
  A missing draft affects only that row. Loss of session or authorization
  stops further submissions. Count confirmed results without redisplaying
  private content. Keep other selections intact when a single draft disappears.
- Keep queued or uncertain mail locked against both send and discard.
  Offer `Check status` (`Check draft status` on iOS) for unknown outcomes.
  Show muted `Queued to send` for queued mail. Android adds `Queued to send
  shortly. Status updates automatically once sent.` and a status check.
  Explain uncertain outcomes, for example `Couldn’t confirm whether this draft
  was deleted. Check status before taking further action.` A confirmed send
  replaces queued progress. Restore actions only after
  confirming an editable draft with current recipients and access.
- For Outlook, confirm deletion before showing `Discarded` (allowing retry only
  after an acknowledged delete still shows the draft). For an uncertain Gmail
  trash action, direct the user to check Gmail without retrying.

## Delivery failures

Keep delivery summaries on conversation cards muted, including bounce
counts. In review, use `Error` for confirmed `Bounced` and `Failed` statuses.
Keep pending and temporary problems muted. Use a success check for `Sent`.
A bounced email remains in Sent and counts once toward `N bounced`,
regardless of the number of affected recipients. Omit zero counts.

- **Android** shows `Bounced` for a single email. Below neutral recipient
  fields show failed addresses with localized reasons. Show up to three in
  full. For four or more show two with an expandable count and `Show less`.
  If all recipients bounced, show `All N recipients bounced`, a shared
  reason only when identical and `Show addresses`.
- **iOS** highlights affected rows and shows `Bounced for <recipients>` or
  `Bounced for N recipients: <recipients>` in the details.

## Verification

- Open a draft from a card and a batch. Compare recipient fields, selectable
  body, provider link and reachable actions with large text. On Android, check
  the screen reader label for a slow image and the visible error if it fails.
- Retry a Gmail timeout without opening review. Check that unavailable mail
  hides private details without changing the card height.
- After a failed Gmail review check on Android, verify the footer message,
  retained selection and fresh confirmation before sending.
- Compare supported, oversized and missing attachments. A changed attachment
  cannot be saved to a previously chosen destination.
- Filter and page through a batch. Check selection, failed rows, changed
  recipients and return from details.
- Cancel or decline approval and reopen. Confirm that only remaining
  eligible drafts can be selected and nothing sends automatically.
- Check mixed outcomes, lost access, queued mail and unknown sends or
  deletions. Status checks must never repeat the action.
- Compare partial and complete bounces against sent totals and recipient details.
