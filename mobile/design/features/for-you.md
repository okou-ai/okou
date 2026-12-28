# For You

Use `For you` for the Inbox entry and detail title. The feed presents
suggestions, automation pause reminders, and credit expiration reminders for the
active workspace one card at a time.

## Inbox entry

Place `For you` at the top of the scrolling Inbox list above Projects and chats,
laid out as a chat row: the same row shape, padding, and alignment as chat rows,
the `20`-unit `hand-heart` glyph in `QuietMark` in the `22`-unit status column,
and the title on the chat titles' edge (`10`-unit gap).

- While unread cards exist, the title turns Medium and the trailing column shows
  the `8`-unit sky `Running` unread dot (the shared chat-row unread mark; no
  numeric badge). On Android, the row's state description names the count (for
  example `3 unread cards`). Inbox `Mark all as read` does not affect For You.
- `For you` leads the list in every state from the first frame on both platforms
  (including above `Your chats will appear here.` on a confirmed empty Inbox).
  Tapping opens For You immediately while the feed loads independently.

## Detail, deck, and dock

Show `For you` over the second line `Okou’s picks to handle` (`Footnote`,
`OnSurface` at `72%`), with no count or place in the deck:

- **Warm ground:** For You is the one page whose ground is not the white canvas:
  the grouped ground (`GroupedBackground`) warmed at the top by a `brand-subtle`
  wash (`55%` → `25%` at `42%` → `0`, a warm brown at night). The brand's line
  brush (in the action amber at `12%` by day and `8%` at night) stands in the
  four corners, each a quarter turn from the last, masked away well before the
  middle where the card is. One drawing spans the header, the body, and the
  space behind the system bars. While a direction is written the ground recedes
  under the page canvas (`80%`), on the same progress as the card.
- **One card at a time:** Only the front card can be read; it stays until it is
  handled (a direction, the member's own direction, or Dismiss). There is no
  swipe paging and no Previous/Next or counter. The card fills the room under
  the header down to the deck's foot above the dock (`2 × 8` layer drop `+ 8`),
  on every phone; it may always take `60%` of the room. Room the text doesn't
  need lies between heading and actions, so the actions stay at the card's foot.
  The dock's room is held on automation and credit cards and while the first
  cards load, so the card's top never moves.
- **Card:** white (`background-50` at night) at `28` sheet radius, `440`
  readable width, `16` phone / `24` wide page insets, `24` above the heading and
  `20` elsewhere. A `Title 3` (`20` SemiBold) title over `Body`
  `OnSurfaceVariant` reason (`8` apart), then `20` to the directions.
- **Source:** a quiet chip above the title (`message-circle` `16`, the source
  chat's title or `View source`, `chevron-right` in `QuietMark`; `Subheadline`
  `OnSurfaceVariant` on `state-hover`, `8` corners, `36` visible height; `48dp`
  touch height on Android). Assistive tech hears `View source` as its click
  label / hint. Hidden while a direction is written.
- **Directions:** each a raised button: label (`Body` Medium) over at most two
  lines of description (`Subheadline` `OnSurfaceVariant`, omitted when blank),
  `16` padding, `14` corners, `FieldFill` (or light/dark contrasting surface on
  iOS) over the card, pressing to `98%` scale over `150ms` (none under reduced
  motion), `8` apart. No trailing chevron and no line saying where it lands;
  TalkBack / VoiceOver hears `Send to a new chat` or `Prepare a draft in the
  existing chat` as the click label / hint. While a choice is under way a `2`
  line runs along the chosen button's foot (amber when it sends, outline/border
  grey when it drafts; still at `60%` under reduced motion) and the other
  directions fade to `50%`. Progress stays on the action that started the
  request, even if another tap arrives before the buttons appear disabled.
- **Dense text scrolls in place:** when the heading runs past the card's room it
  scrolls above the pinned directions, out to the card's edges, fading out
  (`32`) at whichever end more lies. When the directions would leave the heading
  less than a third of the card (large text), heading and directions scroll
  together.
- **Deck:** up to two layers peek under the front card, each the card's fill,
  `8` lower, `4%` narrower, and `14%` fainter than the one above; the deck runs
  out as the cards do and hides while a direction is written.
- **Motion:** everything moves on the shared dock spring (`0.38s` response,
  `86%` damped). A handled card sinks away (fade + scale to `94%` from its foot,
  ease-out over `140ms`) in front while the next rises out of the deck (`8`
  lower, `96%`, solid within the first `30%`); the caught-up and failure panels
  rise `24` from `96%` into the card's place. Under reduced motion every change
  is immediate.
- **Haptics:** Success / Confirm when a card is handled, Error / Reject on an
  action failure.
- **Read semantics:** Mark a card read and decrement the Inbox unread count once
  it stands in front of a resumed / active page. Remove handled, expired, or
  inaccessible cards in place and bring the next card forward.

### Platform differences (Detail, deck, and dock)

- **Android:**
  - Opens full screen on phones or in the detail pane on wide two-pane windows
    under the host's `64dp` small `TopAppBar`.
  - Card has no border or shadow (`16dp` under the app bar), direction buttons
    have no border and use Material ripple plus press scale, and deck layers
    stay flat (no stack shadow).
  - Progress on automation `Enable` and `Dismiss` also locks to the initiating
    button.
  - Action confirmations (`Automation enabled`) and failures float in the page's
    [Snackbar](../shared/state-and-feedback.md#floating-feedback-and-undo) at
    the top directly under the header so the deck never moves and directions are
    never covered. When an error interrupts a confirmation, retire the
    interrupted notice while keeping any newer notice eligible for display.
- **iOS:**
  - In an expanded iPad window, selecting For You highlights its row instead
    of the previous chat and replaces the detail in place. Omit Back. When the
    sidebar is hidden, offer the same Open sidebar control as a conversation.
    A source chat opened from a card still returns to that card.
  - In a compact window or on iPhone, keep the leading `44pt` circular Liquid
    Glass `chevron-left` button (disabled while an action is busy).
  - Card, direction buttons, and deck layers carry a hairline border stroke, and
    the deck layers cast one composite soft shadow (`10pt` radius, `4pt` y,
    `6%` black). A card that scrolls upward under the header fades softly along
    its top edge (`24pt`).
  - Notices float at the top directly under the header over the scene so the
    deck never moves and directions are never covered: errors render in a
    dismissible problem banner (`circle-alert`), and `Automation enabled`
    renders in a plain `circle-check` toast that dismisses after `6s` idle or a
    sideways swipe (with no close button).
  - Choosing a new-chat preset direction or enabling a paused automation passes
    through the iOS third-party AI data sharing consent gate when not yet
    granted.

### Dock

Below a suggestion card, where a chat keeps its composer (`56`-unit row, `8`
gap, `8` above the bottom edge, readable width):

- A floating prompt capsule (`square-pen`, `What do you have in mind?` in
  `Placeholder` grey) opens the member's own direction.
- A floating round `x` button opens [Dismiss](#dismiss)'s menu.
- Automation and credit cards have no dock: it sinks away and returns with the
  next suggestion. The dock fades back in when the direction editor closes.
- **Android:** Uses `48dp` opaque `FloatingControl` surfaces; TalkBack click
  label on the capsule is `Write your own direction`.
- **iOS:** Uses `44pt` Liquid Glass surfaces (matching the Sidebar bottom bar);
  VoiceOver hint on the capsule is
  `Ask a question or describe what you’d like to do.`.

## Directions and send outcomes

Only actions on the visible card, editor, or feedback panel can run. A late tap
after leaving For You, opening the editor, or dismissing feedback cannot send a
preset, change a chat draft, or discard a note. An action already submitted can
finish for its original destination.

- **Existing-chat preset direction:** Verify access, populate the target chat's
  draft while preserving existing text, attachments, and references, confirm the
  direction, and let the user send explicitly. When both drafts have a source,
  keep the target's source (including a forwarded chat or fork) and retain the
  preset's source as additional context.
- **New-chat preset direction:** Submit on tap using shared same-message
  deduplication; on confirmation remove the card and advance (serving as success
  feedback).
- **Custom direction (the dock's capsule):** Opens and focuses the
  [shared composer](composer.md#input-layout) in the dock's place (centered in
  the pane at the dock's own width) with placeholder `What do you have in
  mind?`. Opening and closing are one spring run forwards and backwards: the
  input grows out of the capsule (from `72% × 32%` at the leading foot, fading
  in) while the dock fades, the source chip and directions fade out, and the
  card shrinks to its heading from the foot by exactly what the input takes.
  - There is no close button: Back (or VoiceOver escape on iOS), or a tap beside
    the input / around the card, folds an empty direction away; a tap outside
    when text is present keeps the draft (lowering only the keyboard on iOS).
  - Files the suggestion brings are named above the input (`paperclip`) and
    cannot be removed.
  - Supports attachments, slash workflows, `@` mentions, and **dictation-only**
    [voice input](composer.md#voice-input) (audio is temporary and never
    attached).
  - **Android:**
    - Only a direction for an existing chat says where it goes, with the
      [composer](composer.md)'s destination chip; a new chat needs no line.
      Before first submit, recheck an existing target chat; if confirmed
      deleted, seamlessly redirect to a new chat on the same tap without a
      second confirmation (unlike unavailable
      [Project targets](composer.md#project-target), which require
      re-selection).
    - Refresh the card and its destination chip together, keeping the note and
      attachments. A change to the destination or suggestion background
      invalidates previous taps and attachment confirmations; a pending send
      keeps its original destination and message. While checking a changed chat,
      keep editing available and disable `Send`; a failed lookup affects only
      that chat (keeping refreshed cards and unread count, showing the chat
      error, and rechecking on next refresh or editor reopen—only confirmed
      deletion redirects to `New chat`).
    - A note or mention is required even when uploads are ready. Drafts persist
      when collapsing the editor; `Add to chat` offers camera, photos, files,
      and `Clear draft`; voice hold shows `Release to transcribe` with no slide
      targets.
    - While submitting or unresolved, keep card, destination, text, and
      attachments visible with editing, `+`, `Send`, and attachment removal
      disabled while reconciling under
      [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries).
      On definitive failure, restore editing and ordinary `Send` with one
      actionless Snackbar (`Couldn’t send. Your draft is kept.`) floating under
      the header. Confirmed acceptance clears the card draft and advances the
      deck.
  - **iOS:**
    - Mounts the card's own composer with workspace model and connector
      selection, workflow/mention sources, and dictation-only voice input (no
      separate destination chip above the composer); leaving For You closes and
      discards the in-progress custom direction editor.

### Low space above the keyboard

Currently specified and implemented on Android: when the direction editor is
open with the IME visible and less than `144dp` remains between the normal app
bar and the IME (measured against the normal bar height), temporarily hide the
For You app bar to maximize editor space (keeping Inbox visible in two panes),
leave out the suggestion's file names, zero out extra composer vertical padding
(`2dp` around text), and switch inline attachments to the compact
attachment-count button. Restore the app bar as soon as space reaches `144dp`,
the IME hides, or the editor closes.

On iOS, the card scrolls interactively above the keyboard (dismissing the
keyboard interactively on scroll) and collapses its content room smoothly above
the composer while keeping the header pinned.

## Dismiss

The dock's `x` opens a menu anchored to it, headed
`Tell Okou why. It shapes what comes next.` with the reasons in order: `Done`
(`circle-check`), `Won’t do` (`circle-minus`), `Later` (`clock`),
`Less like this` (`eye-off`), and, after a separator, `Just dismiss` (`x`). A
choice closes the menu and holds the card until it is saved; the card's leaving
is the confirmation. A failure keeps the card and reports it via the page's
Snackbar (Android) or top floating problem banner (iOS).

Automation cards lead with a quiet `System update` chip (`workflow` `16`-unit
icon, `Subheadline` `OnSurfaceVariant` on `state-hover`, `8` corners, `36` min
height, matching the source chip's geometry without a link), then show the title
`Automation paused` (`Title 3` SemiBold), the failure count explanation (`Body`
`OnSurfaceVariant`), the automation itself in an inset card (name in `Body`
Medium over its description in `Subheadline`), then the optional recovery note
(`An automatic recovery attempt was scheduled.`) and `Paused on …`
(`Subheadline` `OnSurfaceVariant`). Compact side-by-side actions: filled
`Enable` (its one commitment; confirms with `Automation enabled` via Snackbar on
Android or top floating toast on iOS) and secondary `Dismiss` (tonal on Android,
outline on iOS).

## Purchased credit expiration

`Purchased credits expire within 7 days` and
`Purchased credits expire within 24 hours` (`Title 2`, `22` SemiBold) format the
balance and deadline in the device locale and time zone
(`"Your expiring balance is <balance>. Use it by <deadline>."` in `Body`
`OnSurfaceVariant`), with a compact secondary button (`circle-check` + `Got it`,
tonal on Android and outline on iOS).
Success removes the card; failure restores `Got it` and reports the error
(`Couldn’t acknowledge the credit expiry reminder.` in a Snackbar on Android;
top problem banner on iOS).

## Loading, empty, and access

Follow [shared read rules](../shared/state-and-feedback.md#content-reads). While
the first cards load (after the shared `250ms` delay on Android), a skeleton
stands in the card's exact place and height, drawn as the card it stands for:
two title lines, four reason lines, and two direction boxes at the foot,
shimmering as one (TalkBack `Loading suggestions`). A failed first read keeps
the header and shows an error card with `Try again` (`Couldn’t load For you`
on Android). If an Android refresh fails with cached cards, keep the selection
and show `Couldn’t refresh For you. Showing the last loaded cards.` in the
page Snackbar. The confirmed empty feed is the caught-up rest on the bare ground:
the rest picture (`104` tall), `All caught up`,
`Okou will bring the next thing here when there is something worth your time.`,
and a compact secondary `Back to chats` (tonal on Android phones, outline on
iOS). Omit this button in the expanded iPad layout even with the sidebar hidden.
Panels rest at `40%` of the room and support pull-to-refresh on iOS.
Isolate cards, read state, and unread counts per workspace.

## Verification

- On Android, fail the first read and retry, then fail a refresh on reentry.
  Check that only the first failure replaces the deck with a retry action.
- Verify the warm ground with its brush corners, card, deck layers, dock,
  caught-up panel, and `System update` (`workflow`) chip on paused automation
  cards in light and dark themes, the card filling the room on small and large
  phones, the sink/rise motion, and the direction opening and closing on one
  spring (immediate with animations off).
- Verify the Inbox entry (`For you` above `Your chats will appear here.` on an
  empty Inbox), unread dot update once the front card is shown, Dismiss menu and
  failure handling, automation enable (`Automation enabled`), and credit
  expiration acknowledgement across light/dark themes and large text.
- On Android: verify `48dp` opaque dock controls, TalkBack labels/click labels
  and unread count description, Snackbar confirmations and error interruption
  replacement, two-pane detail hosting, custom direction destination chip,
  automatic deleted-source fallback to `New chat`, unresolved backoff lock,
  definitive-failure Snackbar + draft preservation, dictation-only voice input,
  and `< 144dp` low-space app-bar collapse/restore at `200%` font scale.
- On iOS: verify compact Back controls, expanded sidebar selection and
  restoration, Liquid Glass dock controls, card/deck
  hairline border and composite deck shadow, top floating problem banner and
  `6s` / swipe-dismiss `Automation enabled` toast under the header, third-party
  AI data sharing consent gate on new-chat presets and automation enable,
  outside-tap empty collapse vs keyboard-only dismiss when text is present, and
  pull-to-refresh on standalone panels.
