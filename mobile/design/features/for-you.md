# For You

## Inbox entry

`For you` leads every [Inbox](inbox.md#chat-and-project-rows) filter from
the first frame, even above an empty list. Use the chat row with `hand-heart`
and the usual unread title and dot. Omit a numeric badge. Android announces
the count, for example `3 unread cards`. `Mark all as read` applies to chats
only. Open the feed immediately while suggestions load independently.

## Detail, deck, and dock

Show `For you` above the Footnote subtitle `Okou’s picks to handle`. Present
one card at a time without a counter, paging controls or swipes. Mark only
the front card read when the page is active. Update the Inbox count then.
Advance when a card is handled, expires or loses access. Keep cards and
read state separate for each workspace.

- Wash warm `GroupedBackground` with `brand-subtle` at `55%` at the top,
  `25%` at `42%` height, and clear at the bottom. Tint the corner brush with
  `PrimaryAction` at `12%` light / `8%` dark, turn it a quarter turn at each
  corner clear of the center, use `OnSurface` at `72%` for the subtitle, and
  cover the scene with the page color at `80%` while editing. Extend the scene
  behind the system bars.
- The card fills the space between header and dock, with room for up to two
  layers below it. Each layer sits `8` units lower, `4%` narrower and `14%`
  fainter. Keep at least `60%` of the available room for the card. Reserve
  dock space during loading and on reminders so the card stays anchored.
- Use a white card (`background-50` at night) with `28` corners, up to `440`
  wide, inset `16` on phones or `24` on wide screens. Leave `24` above the
  heading and `20` elsewhere. Place the Title 3 heading `8` above the muted
  Body explanation and leave `20` before the actions.
- The source chip above a suggestion shows `message-circle`, the chat title
  or `View source`, and `chevron-right`. Use muted Subheadline on
  `state-hover`, `8` corners and `36` visible height. Announce `View source`.
  Returning from the source chat restores the card.
- Pin directions to the foot. Let long headings scroll above them with
  `32`-unit fades at overflowing edges. If less than a third would remain
  for the heading, scroll everything together.
- Use [dock motion](../shared/motion.md#shared-mobile-motion-tokens) as the
  handled card sinks away and the next rises. Give success or failure haptics.
  Float [feedback](../shared/state-and-feedback.md#floating-feedback-and-undo)
  below the header, clear of the actions.

**Android** opens full screen or in the detail pane. Keep the stack flat
`16dp` below the app bar, and host its Snackbar below the header at card width
so feedback never covers directions (an error replaces an interrupted
confirmation).

**iOS** uses hairlines on cards, layers and buttons and one shadow under the
whole stack (`6%` black, radius `10`, y `4`) so the layers separate from the
page without darkening individual cards.
Fade the top of a card scrolling under the header. Use a dismissible
`circle-alert` banner for errors. On iPhone and compact windows disable Back
while an action is busy. On expanded iPad highlight For you and replace the
detail in place. Offer Open sidebar when hidden and omit Back.

### Dock

Below a suggestion, place a `56`-unit row with `8` gaps above and below.
Use [floating controls](../shared/components.md#floating-controls) for the
`square-pen` capsule (`What do you have in mind?`) and round `x` button for
[Dismiss](#dismiss). TalkBack announces `Write your own direction`. VoiceOver
hints `Ask a question or describe what you’d like to do.` Hide the dock
while editing and on system reminders.

## Directions and send outcomes

Show each choice with a Body Medium label and up to two lines of optional
Subheadline description. Use `16` padding, `14` corners and `8` gaps. Give
press feedback on a contrasting surface and announce the outcome as the action hint.

| Direction | Outcome |
| --- | --- |
| `Prepare a draft in the existing chat` | Verify access and add the suggestion to the draft. Preserve text, attachments, references and the draft’s original source. Keep the suggestion’s source as additional context. Let the user send explicitly. |
| `Send to a new chat` | Submit on tap and advance only on confirmation. On iOS, obtain [AI data sharing consent](../shared/state-and-feedback.md#platform-compliance-and-consent-gates) when required. |

Keep progress on the chosen direction, with a `2`-unit `PrimaryAction` sending
bar or a neutral bar for draft preparation. Dim other choices to `50%`. Under
reduced motion hold the bar at `60%`. Only visible, available controls can
act. Leaving the page cannot retarget a submitted
message or trigger another send.

### Write a direction

Expand the capsule into the focused [composer](composer.md#input-layout)
at the same width, keeping its prompt. Dim the scene and collapse the card
to its heading as the source, layers and preset actions recede. Show any
required files above the editor with `paperclip`. They cannot be removed.
Support attachments, slash workflows and mentions. Leave out the microphone.

Back, VoiceOver escape or a tap outside closes an empty editor. With text
present an outside tap preserves the note and on iOS lowers the keyboard.

- **Android** shows a read-only `Send to` destination chip (`FloatingControl`
  with an `OnSurface` label) for an existing chat and requires a note or mention
  even with uploads (collapsing keeps the draft; `Add to chat` offers camera,
  photos, files, and `Clear draft`). With a file attached or still being read,
  tapping outside hides the keyboard and keeps the editor open, even without
  a note. Preserve the note and attachments on refresh. If a
  refresh changes the destination or suggestion context before submission,
  require a fresh `Send` tap (and fresh skip-failed-upload confirmation when
  applicable) and keep `Send` disabled until the destination is verified; if the
  chat is unavailable or access is denied, hide its title, show `Couldn’t open
  this chat.`, and redirect to a new chat only on confirmed deletion (or
  reselect a [Project target](composer.md#project-target) when required). While
  a send is unconfirmed, keep the card, destination, text, and attachments
  visible and locked; acceptance clears the draft and advances, while failure
  restores editing with `Couldn’t send. Your draft is kept.`
- **iOS** includes workspace model and connector choices in the composer.
  Omit a separate destination chip. Leaving For You discards the unfinished
  custom direction.

### Low space above the keyboard

On Android, when the keyboard leaves less than `144dp` below the normal app
bar, hide that bar and suggestion filenames. Keep the other pane visible.
Use the compact attachment count and `2dp` around the text. Restore the
layout when space returns, the keyboard hides or the editor closes.

On iOS, keep the header pinned. Let the card shrink and scroll above the
composer and dismiss the keyboard interactively.

## Dismiss

The dock’s `x` opens `Tell Okou why. It shapes what comes next.` Offer
`Done` (`circle-check`), `Won’t do` (`circle-minus`), `Later` (`clock`),
`Less like this` (`eye-off`), then `Just dismiss` (`x`) after a divider.
Close the menu on selection. Keep the card until saving succeeds, leaving it
in place with feedback on failure.

## System reminders

### Automation paused

Use a noninteractive `System update` chip with `workflow` in the source
chip’s place. Follow `Automation paused` with the failure count, an inset
card naming and describing the automation, the optional note
`An automatic recovery attempt was scheduled.` and `Paused on …`.

Place filled `Enable` beside secondary `Dismiss`. On iOS, check AI data
sharing consent before enabling. Keep progress on the initiating action.
When the card itself confirms activation, bring its new heading into view
even if the reader scrolled down.
Confirm success with `Automation enabled` (a `circle-check` toast on iOS).

If enabling succeeds but the reminder stays because dismissal failed, use
`Automation enabled` as the heading and replace the pause details with
`Couldn’t dismiss this reminder. Try again.` Keep the automation’s name and
description. Offer only `Dismiss`, which retries clearing the reminder.
Keep this confirmation when the same reminder refreshes or returns to view.
A new pause of the same automation offers both actions again.

### Purchased credit expiration

Use `Purchased credits expire within 7 days` or `Purchased credits expire
within 24 hours` in Title 2. Format `Your expiring balance is <balance>.
Use it by <deadline>.` in the device locale and time zone. The secondary
`Got it` action (`circle-check`) removes the reminder on success. On failure,
restore the action and show feedback (`Couldn’t acknowledge the credit expiry
reminder.` on Android).

## Loading, empty, and access

Use [shared reads](../shared/state-and-feedback.md#content-reads). A card
skeleton reserves two title lines, four reason lines and two directions.
TalkBack announces `Loading suggestions`. VoiceOver reports progress.
If the first load fails, keep the header and offer `Try again`
(`Couldn’t load For you` on Android). A failed refresh keeps the current
card. Android reports `Couldn’t refresh For you. Showing the last loaded cards.`

When the deck is empty, display the member’s available reflection in an open
envelope headed `How Okou sees you`. Keep the stamp and fold clear of the
text. Start at the first line and scroll only the body. At accessibility
sizes the heading can scroll with it to preserve reading space.
Without a letter, show the rest illustration (`104` tall), `All caught up` and
`Okou will bring the next thing here when there is something worth your time.`
Keep `Back to chats` outside the scroll area above the bottom safe area on
Android phones and iOS except expanded iPad. Allow pull-to-refresh on iOS.

## Verification

- Open from an empty or filtered Inbox. Check the unread dot before and
  after viewing the front card and switching workspaces.
- Check the stack, dock and long content in light and dark themes, large
  text, reduced motion and a short window above the keyboard. Check that
  the confirmation is visible after scrolling to the end of a long reminder.
- Compare draft preparation with immediate send. Verify consent, the
  original destination and a single submission.
- Check custom direction files and collapse. On Android, paste a file without
  text and tap outside both during and after the read. The editor stays open
  in both cases. Compare denied access, a deleted chat and a rejected send.
  A changed suggestion must prompt again before sending without failed uploads.
- Dismiss a suggestion and acknowledge expiring credits. A failed action
  keeps the card usable.
- Compare a failed enable with a failed dismissal after enabling. When the
  reminder returns, check that only the unfinished action needs a retry.
- Compare initial failure, a failed refresh with cards and the caught-up state.
