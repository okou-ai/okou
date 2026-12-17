# For You

Use `For You` for the Inbox entry and detail title. The feed presents a
suggestion, automation event or credit reminder for the active workspace,
one card at a time.

## Inbox entry

Place the row before all Projects and chats in Inbox, inside the scrolling
list. Reuse the chat `ListItem` padding, typography, ripple, and focus. Use
the 18dp Material Symbols Outlined `volunteer_activism` in the Project
leading slot with an 8dp label gap. Align symbol and title with Project
rows. The complete row is a single touch and keyboard target.

Use a numeric Material 3 `Badge` at the row end only when unread cards
exist in this workspace. The container is at least 16 × 16dp, pill shaped,
with 4dp horizontal padding. Use `labelSmall` (11/16sp) and allow text
scaling. Use the [theme override](../shared/components.md#color-exceptions)
`Primary` / `OnPrimary`. Announce the label and count once, for example
`For You, 3 unread cards`. At zero keep the complete row without a Badge.
The chat list's Mark all read applies to chats only.

Appear once the Inbox has a usable result, from matching authorized local
cache or network confirmation. During the initial unknown list read,
show only the list feedback. With a confirmed empty Inbox, show the row
and `No chats yet` beneath it. The entry opens while the feed's independent
first read is pending. See
[cold start](workspace.md#cold-start-entry-and-readiness).

## Detail and paging

Open a page on phones or the detail pane with a selected Inbox row in two
panes. Use the shared small `TopAppBar`, 64dp baseline and 48dp Back target.
Center the scrolling body with a 560dp width cap and insets of 20dp in one
pane and 32dp in a wide pane. Use `Surface`, `OnSurface`, and
`OnSurfaceVariant`. Use a `titleLarge` heading (22/28sp), `bodyMedium`
reason (14/20sp), 12dp text and section gaps and 8dp between actions. Let
text wrap and the body scroll independently, keeping the bottom controls
reachable above system insets.

- Card order is concrete title, reason, accessible source and available
  directions. Show only actions the user can take. A source action returns
  to the accessible origin conversation. Use a two-line Material 3
  `ListItem` for a suggested direction, with its action as the heading
  and tap result as supporting text. Use a trailing chevron for the row
  that opens the original conversation. Use `TextButton` for
  `Write your own direction`, `Later` and `Feedback`.
- Keep horizontal swipes in the Android card body as a deliberate platform
  difference so users can page with a native touch gesture. Web uses arrow
  keys for manual paging. Use Compose Foundation `HorizontalPager` with one
  card per page. Enable swiping only when the deck has more than one card and
  paging is unlocked. Use the component defaults for tracking, fling, snap,
  thresholds, direction, and edge behavior, moving at most one page per
  gesture. In left-to-right locales a left swipe advances. A short or
  cancelled drag settles on the current page. Keep Android Back gestures
  at the system edge. Each card has independent vertical scroll.
- Keep Previous, position and Next together at the bottom, with 56dp
  minimum height, 12dp horizontal and 4dp vertical padding, and a
  1dp `OutlineVariant` top divider. Center the position and current deck
  total in `labelLarge` and `OnSurfaceVariant`. The first card shows
  `1 / N`, for example `1 / 3`, with `Card 1 of 3` for TalkBack. Use native
  chevron `IconButton` targets with the unavailable end direction disabled.
  Keyboard, touch and TalkBack controls share the same page state. When
  a new page settles, announce its title. Lock user paging while the custom
  direction editor or feedback panel is open or a card action is in progress,
  including submission.

  The position and total show progress through a finite deck of cards to
  act on. This is a deliberate exception to the
  [continuous browsing rule](artifacts-and-sharing.md#continuous-browsing)
  to omit page and total counters and applies only to the For You bottom
  paging bar.

- Mark a card read only after it is the settled visible card in the foreground.
  Update the badge at that point. Peeking at a neighbor, cancelling a drag,
  and preloading preserve its unread state. Revisiting a read card
  restores its body position. Refresh or reentry keeps the current card if
  it survives. Remove handled, expired and inaccessible cards and move to
  the following card or to the previous one at the end.
- Rotation, text scaling and returning from a source preserve the card,
  scroll and focus. Closing restores the Inbox position. In two panes
  switching list filters can leave the feed open. On return, if the row
  is absent from the current filter, focus its list instead.

## Directions and send outcomes

An existing-chat direction checks access, brings the suggestion to that
chat's draft and preserves the user's existing text, attachments and
references. Confirm the direction once the draft is ready and let the user
send. Failure keeps the card and remaining choices. Return restores the
position of an unhandled card.

A preset new-chat send submits on tap. While pending, retain the current
card and use the [shared same-message receipt rules](composer.md#send-and-queue),
including a card handled on another device. Once confirmed, remove the
card and present the next actionable card in order, or the empty state.
This transition is the send success feedback.

`Write your own direction` opens and focuses the shared composer under the
card while keeping its title and reason. Center `ChatComposerField` in
the available pane using the shared [composer width, side insets, and base
style](composer.md#input-layout). Apply the 560dp cap and the feed's side
insets to the scrolling body independently. Use the prompt
`What do you have in mind?`. Above the input, use a selected `InputChip`
with the [shared Send to layout](composer.md#project-target). Use a leading
`chat_bubble` for an existing chat or `edit_square` for `New chat`, followed
by the single-line `Send to` label with the destination name and ellipsis
as needed. The read-only chip has no down chevron and keeps the
[enabled selected colors](../shared/components.md#color-exceptions),
including its `SecondaryContainer` background, throughout editing and submission.
The input announces the full destination. Align the chip's visible start
with the input frame's start. A separate trailing Close icon button aligns
its target with the frame's end and collapses the editor. Reserve the Close target's width
when sizing the chip so they stay clear of each other as the overlay
follows IME insets. Use the [low-space layout](#low-space-above-the-keyboard)
when the keyboard leaves too little room for the editor.

Show the specified chat while editing when it is accessible. With no
specified source, show `New chat` from the start and send there. Before the
first submission, recheck any specified chat. Send to it if it is still
accessible. If the check confirms the chat is gone, including after
deletion during editing, change the destination to `New chat` and send on
the same tap without a second confirmation. If the check cannot establish
the destination, the direction stays unsent and follows the failure behavior
below. This fallback applies to custom directions. An unavailable
[Project target](composer.md#project-target) requires the user to select a
destination again.

Include the card's context and current attachments. Collapsing preserves
the card draft. Confirming a skip removes those failed files from the draft
even if the send is later rejected. Use the shared Chat Options entry,
editing availability, workflow suggestions and
[at-sign mentions](composer.md#at-sign-mention-suggestions).
A direction containing only mentions can be sent. Chat Options offers
Attachments, Record voice and Workflows. Model and connector settings remain scoped to
chats. Touching the card body dismisses suggestions, while touching
the composer preserves them.
Limit suggestion height using the current app-bar height, including zero
while the low-space layout hides the bar.

Use [voice input](composer.md#voice-input) for dictation. Show the microphone
in an empty editor. Tap to record inline and choose To text or Cancel.
On a hold, show the recording surface with Release to transcribe and no
slide targets. Releasing or reaching 60 seconds transcribes the recording
into the original selection. Wait for explicit Send with text or a mention.
Keep the audio temporary and never attach it to a direction. On cancellation,
interruption, failed transcription or a changed selection, discard the audio
and preserve the current draft.

Use the shared draft-attachment preview and thumbnails. Prefer a readable
local staged file; otherwise open an uploaded attachment through the same
authorized artifact preview as chats and load its remote thumbnail. Returning
preserves the card draft and editor state.

- While the original submission is in progress or its result is unknown,
  keep the card, destination, text and attachments visible. Keep `+` and the
  input text start fixed, disable editing, Chat Options and Send, and close
  slash suggestions and any open Chat Options. Disable attachment removal
  and recovery while retaining previews. Continue checking the original
  destination and message in the background. Use the
  [shared send backoff](../shared/state-and-feedback.md#automatic-retries).
  Any safe resend uses the original identifiers and frozen content.
  Continue checking without resending when those identifiers can no longer
  safely prevent duplicates. An unavailable observation alone does not settle
  the send. Reopening a preserved pending draft resumes confirmation.
- If sending fails before dispatch or the original submission is
  definitively rejected, keep the card, text and attachments. Restore
  editing and ordinary Send. Show one shared [Snackbar](../shared/state-and-feedback.md#snackbar-and-undo)
  in the originating pane above the direction editor with
  `Couldn’t send. Your draft is kept.` The Snackbar has no action. The user
  can edit the draft and send it again with Send. Attachment upload actions
  follow the [shared attachment rules](composer.md#attachments).
- Confirmed acceptance clears that card's draft and advances the feed in
  place to the next card or the empty state.

### Low space above the keyboard

Use this layout only while the direction editor is open in the visible
For You pane, the IME is visible, and less than 144dp would remain below
the normal For You app bar. Subtract the top and bottom safe drawing
insets from the pre-IME window height, then subtract the normal app bar
height at the current text size. The bottom inset includes the IME.
Measure against the normal app bar height throughout this layout.
Restore the app bar when the remaining height reaches 144dp, the IME
hides, or the editor closes.

- Hide the For You app bar to give the editor more room. Respect the
  system safe area and keep Inbox visible in two panes. The card body
  scrolls within the space left by the editor.
- Keep the read-only `Send to` chip 6dp above the frame and reserve 48dp
  at the frame end for `Close editor`. Reduce the Close row from 48dp
  to a 32dp minimum. Grow it so the row plus the existing 4dp composer top
  inset can fit the greater of the default `InputChip` height and the
  scaled `labelLarge` line height, plus the 6dp gap.
- Set the extra bottom inset and the frame's top and bottom padding to 0dp.
  Use 2dp above and below the input text. Keep the shared frame width,
  side insets and base style. The
  [pre-IME height rule](composer.md#short-windows-and-keyboard) still
  determines single-line editing.
- Show the shared attachment-count button in the input actions when the
  draft contains attachments. Open the attachment sheet from that button.
  If opening the sheet dismisses the IME, keep the sheet open through the
  layout change. In a regular-height window with sufficient space, return
  to the inline strip when the sheet closes.

## Feedback

Open the shared panel over the current card with `Feedback`. Use the
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs),
including full-screen at compact height. Use a single-line Material 3
`ListItem` with a 24dp Material Symbols Outlined leading icon for each
reason. Use `check_circle`, `block`, `schedule`, `thumb_down`, and
`close` for already done, unplanned, later, fewer similar suggestions,
and dismiss. The [transparent container exception](../shared/components.md#color-exceptions)
applies at rest and when disabled. Text, icon, padding, shape and state
layers use the standard row. Tap the whole row to submit and keep it
disabled in flight. Close the panel and advance on success. When a
submission fails, hold the card and panel and place the Snackbar between
the reasons and Cancel. Keep Cancel in place and let the reasons scroll
clear of the Snackbar so the original option can be tapped again. If the
overlay would leave less than a 48dp touch target in the body, let the
notice scroll with the reasons. When Cancel cannot be pinned, scroll the
entire panel.
Cancel, Back, or scrim dismissal restores the card scroll and Feedback focus.
When the direction editor's `Chat Options` or its `Workflows` panel takes over
Snackbar feedback, show the notice there until the panel closes or the notice ends.

`Later` and `Dismiss this reminder` update the card list on confirmation. For an
automation pause, name the affected rule and reason, and use a filled
`Button` for `Re-enable` and a `TextButton` for dismissal. Dismissing the
reminder leaves the rule unchanged. Show one success Snackbar for the
otherwise invisible confirmed re-enable. Opening a conversation exposes
the result in that destination. While the card is submitting, use local
feedback and prevent repeated actions. On failure keep the card and any
input and reenable the original action. Page notices use the shared
Snackbar overlay above the pager or input with its auto-dismiss duration.

## Purchased credit expiration

Use the same card for `Purchased credits expire within 7 days` and
`Purchased credits expire within 24 hours`. Format the affected amount and
expiration in the current locale and device time zone.

Place a full-width Material 3 `OutlinedButton` below the body with
`Got it` and an 18dp `check_circle` 8dp before the text. Use its native
padding, default theme colors and ripple. Baseline visible height is 40dp
with at least a 48 × 48dp touch area. Apply the common card read rule.
Keep the button in place and disabled during acknowledgement. On success
remove the reminder and show the next card or empty. On failure show
`Couldn’t acknowledge the credit expiry reminder.` in a shared
Snackbar beneath the card and restore `Got it` as the original action.

## Loading, empty, and access

Use the shared first-read threshold and content-sized skeleton when the
feed has no cache. On a terminal first-read failure keep the title and Back
and show `Couldn’t load For You` in the body. Recovery uses the existing
automatic read triggers under [shared read feedback](../shared/state-and-feedback.md#content-reads).
With cards already available, preserve them and their scroll on refresh and
show a Snackbar on final refresh failure. The confirmed empty feed shows
`Nothing new for now` and retains the Inbox entry. A workspace change isolates
read state, cards and unread count. Remove an unavailable source's actions
or the whole card when the card itself becomes inaccessible.

## Acceptance scenarios

- In a custom direction, select a Chat or Project from `@` suggestions.
  Send with only that reference and verify it is preserved in the
  direction note. Confirm suggestions close when editing locks.

- With three cards, verify the bottom bar shows `1 / 3` and TalkBack reads
  `Card 1 of 3`. Swipe in the card body to the second card and use Previous
  to return. Verify the visual and spoken position follow the selected card.
  Verify a swipe keeps the current card when the custom direction editor
  or feedback panel is open and during a pending card submission.
- Show unread counts 3, 2, 1 and zero by settling pages. Repeat with a
  short swipe, a cancelled swipe, and a prefetched neighbor. Rotate or
  change scale while reading and check per-card scroll and focus.
- Switch light, dark and palette, then verify numeric Badge colors, long
  badge text, alignment at large font and scrolling with the Inbox row.
- Compare first open with cache, no-cache skeleton, empty, and terminal
  failure. Retain Back and exercise the business-triggered recovery.
- Compare the direction frame's horizontal bounds and base style with new
  and existing chat at the same pre-IME window size and pane width on a
  phone and in two panes. Repeat in both height modes as the IME opens and
  closes. Check that the frame edges stay fixed when the For You exception
  starts or ends. Verify the body keeps its own margins and the chip and
  Close align with the frame and stay clear of each other for a long name.
- Compose with an accessible source and without one. Verify the selected
  read-only chip in light and dark, with the chat or new-chat icon before the
  label and no down chevron. Check the single-line label at large text sizes
  and the full destination in the input's accessible name. In a short window
  with the IME open, verify Close is independently reachable. Collapse and
  reopen the draft. Send to the accessible source, then repeat with no
  source and verify the send goes to `New chat`. Delete a displayed source
  before Send and verify one send to `New chat` without a second
  confirmation.
- Fail the destination check before dispatch, then definitively reject a
  submission. In each case verify one Snackbar above the direction editor
  with no action, preserved text and attachments, and a usable input and
  ordinary Send. Edit the text and send the updated draft successfully.
- Lose the response after submitting a direction. While checking, verify
  the frozen destination and retained input, with editing and Send disabled.
  Confirm the original message and verify one accepted input, a cleared
  draft, and advancement to the next card. Observe an exact rejection in
  the same scenario and verify the draft is editable again.
- In a regular-height window, leave 144dp below the normal app bar with
  the IME visible, then reduce that space below 144dp. Verify the app bar
  disappears only below the threshold. Type and send an eligible direction
  with the IME open. On another draft, use `Close editor` with the IME open,
  verify the app bar returns, and reopen the editor to check draft retention.
  Exercise low space in a short window and in two panes. Check that Inbox
  stays visible in two panes and the chip clears the system safe area at
  large text sizes.
- With attachments in a regular-height window, reduce space with the IME
  visible. Verify the count button replaces the inline strip and opens
  the attachment sheet. Dismiss the IME and close the sheet. Verify the
  app bar and inline strip return with the original text and attachments.
- Open Feedback and verify the native list row against the panel surface.
  Fail a submission and scroll the original row clear of the visible
  Snackbar to resubmit it.
  On a regular-height phone, verify Cancel stays in place. At compact
  height and large text sizes, check the full-width header and scroll to
  the notice and the original row. With a direction error visible, open
  Options and close it again. Verify a single notice follows that handoff.
  Repeat credit acknowledgement failure and recovery from `Got it`.
