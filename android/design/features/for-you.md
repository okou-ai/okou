# For You

Use `For you` for the Inbox entry and detail title. The feed presents
suggestions, automation pause reminders, and credit expiration reminders for
the active workspace one card at a time.

## Inbox entry

Place `For you` at the top of the scrolling Inbox list above Projects and
chats, laid out as a chat row: the full-pill row shape, padding, ripple, and
focus of chat rows, the `20dp`
`hand-heart` glyph in `QuietMark` in the `22dp` status column, and the title on
the chat titles' edge (`10dp` gap).

- While unread cards exist, the title turns Medium and the trailing column
  shows the `8dp` sky `Running` unread dot (the shared chat-row unread mark;
  no numeric badge). The row's state description names the count (for example
  `3 unread cards`). Inbox `Mark all as read` does not affect For You.
- Show the row once Inbox has a usable result (cache or network confirmation),
  including above `No chats yet` on a confirmed empty Inbox. Tapping opens For
  You immediately while the feed loads independently.

## Detail, deck, and dock

Open full screen on phones or in the detail pane on wide windows under the
host's `64dp` small `TopAppBar`: the title `For you` over a second
line, `Okou’s picks to handle` (`bodySmall`, `OnSurface` at `72%`); no count or
place in the deck.

- **Warm ground:** For You is the one page whose ground is not the white canvas:
  the grouped ground (`GroupedBackground`) warmed at the top by a `brandSubtle`
  wash (`55%` → `25%` at `42%` → `0`, a warm brown at night). The brand's line
  brush (in the action amber at `12%` by day and `8%` at night)
  stands in the four corners, each a quarter turn from the last, masked away
  well before the middle where the card is. One drawing
  spans the app bar, the body and the space behind the system bars. While a
  direction is written the ground recedes under the page canvas (`80%`), on the
  same progress as the card.
- **One card at a time:** Only the front card can be read; it stays until it is
  handled (a direction, the member's own direction, or Dismiss). There is no
  swipe paging and no Previous/Next or counter. The card fills the room from
  `16dp` under the app bar down to the
  deck's foot above the dock (`2 × 8dp` layer drop `+ 8dp`), on every phone;
  it may always take `60%` of the room. Room the text doesn't need lies between
  heading and actions, so the actions stay at the card's foot. The dock's room is
  held on automation and credit cards and while the first cards load, so the
  card's top never moves.
- **Card:** white (`background-50` at night) at `28dp` sheet radius, no border
  or shadow, `440dp` readable width, `16dp` phone / `24dp` wide page insets,
  `24dp` above the heading and `20dp` elsewhere. A Title 3 (`20sp` SemiBold)
  title over `bodyLarge` `OnSurfaceVariant` reason (`8dp` apart), then `20dp` to
  the directions.
- **Source:** a quiet chip above the title (`message-circle` `16dp`, the source
  chat's title or `View source`, `chevron-right` in `quietMark`; `bodyMedium`
  `OnSurfaceVariant` on the `stateHover` layer, `8dp` corners, `36dp` visible /
  `48dp` touch height). TalkBack hears `View source` as its click label. Hidden
  while a direction is written.
- **Directions:** each a raised button: label (`bodyLarge` medium) over at most
  two lines of description (`bodyMedium` `OnSurfaceVariant`, omitted when
  blank), `16dp` padding, `14dp` corners, `FieldFill` over the card with no
  line, Material ripple plus a `150ms` press ease-in to `98%` (none under
  reduced motion), `8dp` apart. No trailing chevron and no line saying where it
  lands; TalkBack hears `Send to a new chat` or `Prepare a draft in the existing
  chat` as the click label. While a choice is under way a `2dp` line runs along
  the chosen button's foot (amber when it sends, `Outline` when it drafts; still
  at `60%` under reduced motion) and the other directions fade to `50%`.
  Progress stays on the action that started the request, even if another
  tap arrives before the buttons appear disabled. This also applies to
  Enable and Dismiss on automation cards.
- **Dense text scrolls in place:** when the heading runs past the card's room it
  scrolls above the pinned directions, out to the card's edges, fading out
  (`32dp`) at whichever end more lies. When the directions would leave the
  heading less than a third of the card (large text), heading and directions
  scroll together.
- **Deck:** up to two layers peek under the front card, each the card's fill,
  `8dp` lower, `4%` narrower and `14%` fainter than the one above, flat (no
  stack shadow: Android keeps elevation for layers that float over content); the
  deck runs out as the cards do and hides while a direction is written.
- **Motion:** everything moves on the shared dock spring (`0.38s` response,
  `86%` damped). A handled card sinks away (fade + scale
  to `94%` from its foot, ease-out over `140ms`) in front while the next rises
  out of the deck (`8dp` lower, `96%`, solid within the first `30%`); the
  caught-up and failure panels rise `24dp` from `96%` into the card's place.
  Under reduced motion every change is immediate.
- **Haptics:** `Confirm` when a card is handled, `Reject` on an action failure.
- **Read semantics:** Mark a card read and decrement the Inbox unread count once it
  stands in front of a resumed page (after one frame). Remove handled, expired,
  or inaccessible cards in place and bring the next card forward.

### Dock

Below a suggestion card, where a chat keeps its composer (`56dp` row, `8dp`
gap, `8dp` above the bottom edge, readable width):

- The shared floating prompt capsule (`square-pen`,
  `What do you have in mind?` in the placeholder grey) opens the
  member's own direction; TalkBack click label `Write your own direction`.
- A floating round `x` button opens [Dismiss](#dismiss)'s menu.
- Automation and credit cards have no dock: it sinks away and returns with the
  next suggestion. The dock fades back in when the direction editor closes.

## Directions and send outcomes

Only actions on the visible card, editor or feedback panel can run. A late
tap after leaving For You, opening the editor or dismissing feedback cannot
send a preset, change a chat draft or discard a note. An action already
submitted can finish for its original destination.

- **Existing-chat preset direction:** Verify access, populate the target chat's
  draft while preserving existing text, attachments, and references, confirm
  the direction, and let the user send explicitly. When both drafts have a
  source, keep the target's source (including a forwarded chat or fork) and
  retain the preset's source as additional context.
- **New-chat preset direction:** Submit on tap using shared same-message
  deduplication; on confirmation remove the card and advance (serving as
  success feedback).
- **Custom direction (the dock's capsule):** Opens and focuses the
  [shared composer](composer.md#input-layout) in the dock's place (centered in
  the pane at the dock's own width) with placeholder `What do you have in mind?`.
  Opening and closing are one spring run forwards and backwards: the input grows
  out of the capsule (from `72%` × `32%` at the leading foot, fading in) while
  the dock fades, the source chip and directions fade out, and the card shrinks
  to its heading from the foot by exactly what the input takes.
  - There is no close button: Back, or a tap beside the input, folds the
    direction away. A tap beside it keeps an input that holds words.
  - Files the suggestion brings are named above the input (`paperclip`) and
    cannot be removed.
  - Only a direction for an existing chat says where it goes, with the
    [composer](composer.md)'s destination chip; a new chat needs no line.
    Before first submit, recheck an existing target chat; if confirmed deleted,
    seamlessly redirect to a new chat on the same tap without a second
    confirmation (unlike unavailable
    [Project targets](composer.md#project-target), which require re-selection).
  - Refresh the card and its destination chip together. Keep the note and
    attachments. A change to the destination or the suggestion background
    invalidates previous taps and attachment confirmations. A pending send
    keeps its original destination and message.
  - While checking a changed chat, keep editing available and disable Send.
    A failed lookup affects only that chat. Keep the refreshed cards and
    unread count, show the chat error and check again on the next refresh
    or when the editor reopens. Only a confirmed deletion redirects to
    `New chat`.
  - A note or mention is required even when uploads are ready. Supports
    attachments, drafts (preserved when collapsing the editor),
    `Add to chat` (camera, photos, files and `Clear draft`), slash workflows,
    `@` mentions (mention-only sends allowed), and **dictation-only** [voice
    input](composer.md#voice-input) (hold shows `Release to transcribe` with no
    slide targets; audio is temporary and never attached).
  - While submitting or unresolved, keep card, destination, text, and
    attachments visible with editing, `+`, `Send`, and attachment removal
    disabled while reconciling under
    [shared ongoing backoff](../../../mobile/design/shared/state-and-feedback.md#automatic-retries).
    On definitive failure, restore editing and ordinary `Send` with one
    actionless Snackbar (`Couldn’t send. Your draft is kept.`) above the
    editor. Confirmed acceptance clears the card draft and advances the deck.

### Low space above the keyboard

When the direction editor is open with the IME visible and less than `144dp`
remains between the normal app bar and the IME (measured against the normal bar
height), temporarily hide the For You app bar to maximize editor space (keeping
Inbox visible in two panes), leave out the suggestion's file names, zero out
extra composer vertical padding (`2dp` around text), and switch inline
attachments to the compact attachment-count button. Restore the app bar as soon
as space reaches `144dp`, the IME hides, or the editor closes.

## Dismiss

The dock's `x` opens a menu anchored to it, headed `Tell Okou why. It
shapes what comes next.` with the reasons in order: `Done`, `Won’t do`,
`Later`, `Less like this`, and, after a separator, `Just dismiss`. A choice
closes the menu and holds the card until it is saved; the card's leaving is the
confirmation. A failure keeps the card and says so in the page's Snackbar.

Automation cards show the title `Automation paused`, the failure count
(`bodyLarge` `OnSurfaceVariant`), the automation itself in an inset card (name
in `bodyLarge` medium over its description in `bodyMedium`), then the recovery
note and `Paused on …` (`bodyMedium` `OnSurfaceVariant`). Compact side-by-side
actions: filled `Enable` (its one commitment; one success Snackbar on
confirmation) and a tonal `Dismiss`. When an error interrupts a confirmation,
retire the interrupted notice. Keep any newer notice eligible for display.

## Purchased credit expiration

`Purchased credits expire within 7 days` and `Purchased credits expire within 24
hours` (`titleLarge`, `22sp` SemiBold) format amount and expiration in the device
locale and time zone (`bodyLarge` `OnSurfaceVariant`), with a compact tonal
button (`18dp` `circle-check` + `Got it`). Success removes the card; failure
shows `Couldn’t acknowledge the credit expiry reminder.` in a Snackbar and
restores `Got it`.

## Loading, empty, and access

Follow [shared read rules](../../../mobile/design/shared/state-and-feedback.md#content-reads). While
the first cards load (after the shared `250ms` delay), a skeleton stands in the
card's exact place and height, drawn as the card it stands for: two title lines,
four reason lines, and two direction boxes at the foot, shimmering as one
(TalkBack `Loading suggestions`). A failed first read keeps title and Back and
says `Couldn’t load For you` on the card with `Retry`. The confirmed empty feed
is the caught-up rest on the bare ground: the rest picture (`104dp` tall), `All
caught up`, one supporting line, and a tonal `Back to chats` on phones (the same
step as system Back). Panels rest at `40%` of the room rather than its middle.
Isolate cards, read state, and unread counts per workspace.

## Verification

- Verify the warm ground with its brush corners, card, deck layers, dock, and
  caught-up panel in light and dark themes, the card filling the room on small
  and large phones, the sink/rise motion and the direction opening and closing
  on one spring (immediate with animations off).
- Verify the Inbox entry's unread dot and count update once the front card is
  shown, and the dock's and directions' TalkBack labels and click labels.
- Verify custom direction sending, automatic deleted-source fallback to
  `New chat`, unresolved backoff lock, definitive-failure Snackbar + draft
  preservation, dictation-only voice input, and `< 144dp` low-space app-bar
  collapse/restore.
- Verify the Dismiss menu and its failure, automation enable, credit
  expiration acknowledgement, and light/dark + `200%` font layout.
