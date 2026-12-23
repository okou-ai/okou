# For You

Use `For You` for the Inbox entry and detail title. The feed presents
suggestions, automation pause reminders, and credit expiration reminders for
the active workspace one card at a time.

## Inbox entry

Place `For You` at the top of the scrolling Inbox list above Projects and
chats, reusing chat `ListItem` padding, typography, ripple, and focus. Place
the `18dp` `volunteer_activism` icon in the Project leading slot (`8dp` gap,
aligned with Project rows).

- Show a trailing pill numeric Material 3 `Badge` (`>= 16 × 16dp`, `4dp` side
  padding, `labelSmall`, `Primary` / `OnPrimary` per
  [color exceptions](../shared/foundations.md#color-exceptions)) only when
  unread cards exist, announcing e.g. `For You, 3 unread cards`. Omit the badge
  at zero. Inbox `Mark all as read` does not affect For You.
- Show the row once Inbox has a usable result (cache or network confirmation),
  including above `No chats yet` on a confirmed empty Inbox. Tapping opens For
  You immediately while the feed loads independently.

## Detail and paging

Open full screen on phones or in the detail pane on wide windows (`64dp` small
`TopAppBar`, `560dp` centered body width cap, `20dp` phone / `32dp` wide side
insets, `titleLarge` card heading, `bodyMedium` reason, `12dp` section gaps,
`8dp` action gaps, independent vertical scroll per card).

- **Card structure:** Concrete title, reason, accessible source action (opening
  the origin conversation), and available directions. Show suggested directions
  as two-line Material 3 `ListItem` rows (trailing chevron when opening the
  original chat) and `Write your own direction`, `Later`, and `Feedback` as
  `TextButton`s.
- **Horizontal paging:** Support native swipe paging across cards (at most one
  card per gesture, enabled only when > 1 card exists and unlocked; lock paging
  while the custom direction editor or feedback panel is open or a card action
  is submitting). Keep system edge Back unobstructed.
- **Bottom paging bar:** `>= 56dp` height, `12dp` horizontal / `4dp` vertical
  padding, `1dp` `OutlineVariant` top divider, Previous and Next `IconButton`s
  (disabled at ends), and centered `labelLarge` `OnSurfaceVariant` counter
  (`1 / 3`; TalkBack `Card 1 of 3`). Showing position/total is a deliberate
  exception to the counterless continuous-browsing rule because For You is a
  finite action deck.
- **Read semantics:** Mark a card read and decrement the Inbox badge only once
  it settles in the foreground (not during peeks, cancelled drags, or
  preloads). Remove handled, expired, or inaccessible cards in place and
  advance to the next card (or previous at the end).

## Directions and send outcomes

- **Existing-chat preset direction:** Verify access, populate the target chat's
  draft while preserving existing text, attachments, and references, confirm
  the direction, and let the user send explicitly. When both drafts have a
  source, keep the target's source (including a forwarded chat or fork) and
  retain the preset's source as additional context.
- **New-chat preset direction:** Submit on tap using shared same-message
  deduplication; on confirmation remove the card and advance (serving as
  success feedback).
- **Custom direction (`Write your own direction`):** Opens and focuses the
  [shared composer](composer.md#input-layout) below the card (centered to the
  pane's full composer width independently of the `560dp` body cap) with
  placeholder `What do you have in mind?`.
  - Above the frame, show a read-only selected `InputChip` (`chat_bubble` for
    an existing chat or `edit_square` for `New chat`, single-line `Send to …`
    label, no down chevron, keeping `SecondaryContainer` enabled selected
    colors throughout editing/submission per
    [color exceptions](../shared/foundations.md#color-exceptions)) aligned to
    the frame start, with a separate `48dp` `Close editor` button aligned to
    the frame end.
  - Show the source chat if accessible, else `New chat`. Before first submit,
    recheck an existing target chat; if confirmed deleted, seamlessly redirect
    to `New chat` on the same tap without a second confirmation (unlike
    unavailable [Project targets](composer.md#project-target), which require
    re-selection).
  - Supports attachments, drafts (preserved when collapsing the editor),
    `Chat options` (`Attachments`, `Record voice`, `Workflows`—model settings
    stay scoped to chats), slash workflows, `@` mentions (mention-only sends
    allowed), and **dictation-only** [voice input](composer.md#voice-input)
    (hold shows `Release to transcribe` with no slide targets; audio is
    temporary and never attached).
  - While submitting or unresolved, keep card, destination, text, and
    attachments visible with editing, `+`, `Send`, and attachment removal
    disabled while reconciling under
    [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries).
    On definitive failure, restore editing and ordinary `Send` with one
    actionless Snackbar (`Couldn’t send. Your draft is kept.`) above the
    editor. Confirmed acceptance clears the card draft and advances the deck.

### Low space above the keyboard

When the direction editor is open with the IME visible and less than `144dp`
remains between the normal app bar and the IME (measured against the normal bar
height), temporarily hide the For You app bar to maximize editor space (keeping
Inbox visible in two panes), tighten the `Send to` / Close row to `>= 32dp`
(growing for font scale), zero out extra composer vertical padding (`2dp`
around text), and switch inline attachments to the compact attachment-count
button. Restore the app bar as soon as space reaches `144dp`, the IME hides, or
the editor closes.

## Feedback

`Feedback` opens the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
listing single-line transparent `ListItem` rows (`check_circle` `I’ve already
done this`, `block` `I’m not planning to do this`, `schedule` `Later`,
`thumb_down` `Less like this`, `close` `Dismiss this suggestion` per
[color exceptions](../shared/foundations.md#color-exceptions)). Tap
submits and disables the row; success closes and advances. Failure keeps the
panel open and places the Snackbar between reasons and pinned `Cancel`
(scrolling reasons clear of the Snackbar, or scrolling the panel when tight).

`Later` and `Dismiss this reminder` update the deck on confirmation. Automation
pause cards name the paused rule and reason with a filled `Re-enable` button
(showing one success Snackbar on confirmation) and `TextButton` dismissal.
When an error interrupts a confirmation, retire the interrupted notice. Keep
any newer notice eligible for display.

## Purchased credit expiration

`Purchased credits expire within 7 days` and `Purchased credits expire within
24 hours` format amount and expiration in the device locale and time zone, with
a full-width `OutlinedButton` (`18dp` `check_circle` + `Got it`). Success
removes the card; failure shows
`Couldn’t acknowledge the credit expiry reminder.` in a Snackbar and restores
`Got it`.

## Loading, empty, and access

Follow [shared read rules](../shared/state-and-feedback.md#content-reads).
Terminal first-read failure keeps title and Back and displays
`Couldn’t load For You` (no manual retry button). Confirmed empty feed shows
`Nothing new for now` while keeping the Inbox entry. Isolate cards, read state,
and badge counts per workspace.

## Verification

- Verify Inbox unread badge visibility/count updates on settled pages only (not
  peeks or cancelled swipes) and `Card X of N` TalkBack semantics.
- Verify custom direction sending, automatic deleted-source fallback to
  `New chat`, unresolved backoff lock, definitive-failure Snackbar + draft
  preservation, dictation-only voice input, and `< 144dp` low-space app-bar
  collapse/restore.
- Verify Feedback panel error scrolling, automation re-enable, credit
  expiration acknowledgement, and light/dark + `200%` font layout.
