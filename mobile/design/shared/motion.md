# Motion

## Timing, curves, and reduced motion

Both mobile clients share one product motion vocabulary (see
[Android Design System](../../../docs/android/android-design-system.md#typography-layout-and-motion)
and
[Mobile Design System](../../../docs/ios/mobile-design-system.md#typography-layout-and-motion)).
System navigation, sheets, the keyboard, and system choosers keep each
platform's native transitions unless explicitly specified below. Update
background refreshes, progress numbers, and same-size states in place without
motion.

### Shared mobile motion tokens

| Token        | Timing                              | Standard use                                                                          |
| ------------ | ----------------------------------- | ------------------------------------------------------------------------------------- |
| `press`      | `150ms` ease-out                    | Presses, tints, fades, badges, tabs, search categories, composer popups               |
| `transition` | `250ms` ease-in-out                 | Content that moves or changes, the jump to the latest message, grouped-page grounds   |
| `disclosure` | Spring, `0.35s` response, no bounce | Unfolding: Projects, cards, inline details, and any height that follows its content   |
| `composer`   | `220ms` ease-in-out                 | The composer opening and folding                                                      |
| `send`       | `200ms`, `(0.2, 0.4, 0.4, 1)`       | A sent message traveling to its bubble                                                |
| `dock`       | Spring, `0.38s` response, `86%` damped | The For You deck and dock settling                                                 |

### Shared rhythmic timings and clocks

A movement with several parts runs on one progress value that every part reads;
parallel animations with the same duration still drift apart.

- **New-chat greeting:** Each locale-segmented word unit animates over `720ms`
  (`(0.22, 1, 0.36, 1)`) starting `70ms` apart (total stagger span capped at
  `560ms` above 8 segments) on one shared clock while native single-paragraph
  typography owns layout; drop blur filters below `0.5` units and drop all
  entrance layers/renderers once settled or under reduced motion.
- **Working spinner:** A `14`-unit `Running` arc over `28%` of a circle on a
  `20%` track of the same blue, one turn per second (`1s`). All visible
  spinners turn in phase on one shared clock.
- **Running indicator dot:** `2.4s` breathing cycle (`0.64×`/`34%` to
  `0.88×`/`52%` with a `1.56×` ring spread) on one shared clock.
- **Skeleton shimmer:** A soft band of the page's ground (`40%` width, `60%`
  lift), slanted `12°`, sweeps across skeleton blocks every `1.6s` (on Android,
  blocks read one shared clock in window coordinates so separate blocks shimmer
  as one; on iOS, each skeleton group runs a `1.6s` masked linear sweep).
- **Utility intervals:** Dictation waveform samples every `50ms`; animated
  Okou avatar steps at `30 fps` on iOS (native display frame rate on Android
  over a conversation-owned `8s` cycle); "Copied" confirmations hold for `1.5s`.

### Continuity and reduced motion

- **Continuity and anchoring:** Always reverse interrupted animations from
  their current visible value. Reflow window or pane resizes immediately in
  place. When user-driven content changes height (supporting text, banners,
  Snackbars, panel substeps), anchor the outer sheet, dialog, or bar edge while
  keeping animated content top-aligned inside its changing bounds.
- **Reduced motion (Android zero animation scale / iOS Reduce Motion):** Apply
  all final states, positions, and heights immediately while preserving scroll
  anchors, focus, gesture tracking, and static status indicators. On Android,
  indeterminate circular progress renders as a static three-quarter arc
  (`OnSurfaceVariant` by default, or the control's content color), while iOS
  uses native system spinners; the working spinner holds still as a `70%` arc
  from the top; the running dot
  holds static; on Android, skeletons hold still as static blocks with no
  travelling shimmer or opacity pulse (on iOS they stop travelling and breathe
  between `100%` and `70%` opacity over `2s`); elapsed-time loading thresholds
  (`250ms` on Android; `100ms` for iOS chat first loads) still run normally.

### Platform differences (Timing and chrome)

- **Android:** Adds platform-specific motion tokens for Android navigation and
  overlays:
  - `page`: `360ms`, `(0.35, 0, 0.1, 1)` for full-width page slide-over.
  - `chrome`: `200ms` with standard easing `(0.2, 0, 0, 1)`, decelerating entry
    `(0, 0, 0, 1)`, and accelerating exit `(0.3, 0, 1, 1)` for title
    crossfades, send-destination overlays, and sheet levels (in-place header
    search uses `transition` at `250ms`).
  - `hold reveal`: `400ms` for the hold-to-talk panel opening from its button.
- **iOS:** Navigation pushes/pops, interactive edge-swipe back, and sheet
  detents are system-owned. Send-transition composer motion synchronizes with
  the system keyboard animation curve when the keyboard is changing.

## Page transitions and predictive Back

- **Android:** Primary page pushes/pops and secondary drill-downs use a
  symmetric **`360ms` full-width opaque horizontal slide-over with `25%`
  underlay parallax**:
  - **Push:** Slide the opaque entering page across `100%` of the viewport
    width from end to start with a `16dp` leading-edge shadow (peaking at `14%`
    black and clearing at rest), while parallaxing the departing underlay `25%`
    toward start under a darkening scrim (`0%` → `12%` black).
  - **Standard pop** (toolbar Back, programmatic pop, 3-button Back): Symmetric
    inverse—slide the top page `100%` toward end as its shadow fades and return
    the underlay across `25%` as the `12%` scrim lifts (mirroring start/end in
    RTL). Interrupting an in-flight push returns the underlay smoothly from its
    current offset without snapping.
  - **Wide-pane clipping:** Clip detail-pane motion to the detail pane while
    keeping the start pane stationary. Expanding or closing full-screen code
    transitions across the full window as the split layout returns. Wide peer
    switches (selecting another chat or tool in the list) update immediately
    without fading.
  - **Input isolation:** Keep departing content visible through its exit while
    giving touch, keyboard focus, accessibility, and Back exclusively to the
    active destination. Block input at the layer boundary. Buttons use the same
    availability and styling rules throughout a slide, swipe, or crossfade.
    Back alone must never dim an action. Continue showing real state changes
    such as playback stopping or transcription finishing. Check an intermediate
    frame as well as both endpoints, including a cancelled swipe.
  - **Predictive Back (physical edge swipe):** Track the opaque top page `1:1`
    linearly away from the swipe edge while parallaxing the live underlying
    page `25%` in the same direction as the `12%` scrim lifts. Skip drawing the
    underlay and scrim until drag progress is non-zero. On release, finish from
    current progress; on cancel, rewind smoothly to rest. Edge-free Back
    presses (such as 3-button navigation) and Back started during a settling
    transition skip predictive drag and run the standard `360ms` slide-over
    pop. The slide starts once the entering page has composed and drawn two
    off-screen settle frames, then runs on standard wall-clock transition
    timing.
- **iOS:** Page pushes, pops, and interactive edge-swipe back use native
  UIKit/SwiftUI navigation transitions and native gesture arbitration.

See [Back and restoration](layout-and-navigation.md#back-stack-and-live-predictive-previews)
for Android live-underlay side-effect deferral and guarded Back routes.

## Sending a message

The text the reader typed becomes the message. One `send` progress (`200ms`,
`(0.2, 0.4, 0.4, 1)`) drives all of it on both Android and iOS:

- The text leaves the composer from where it was drawn and travels to its
  bubble. Its frame, wrap width, and size move together, and the bubble's fill
  is complete halfway. The bubble itself stays empty until the text lands.
- The transcript moves up under it to its new end, and the composer folds
  behind it. On Android, the composer starts at its displayed height even
  when the sent draft spans several lines or includes quotes. If the reader
  resumes editing, the composer takes over from its displayed position and
  reopens over the usual `220ms`, even if the message lands sooner. A second
  send starts folding from the height on screen. A reader far up in the chat
  first returns to just above the new message, so the travel is always
  short. On iOS the fold uses `composer` timing, synchronized
  with the system keyboard curve when the keyboard animates.
- The activity line keeps its place and fades in over `160ms` after landing.
- A message with files, quotes or mentions, or a voice clip—or on Android more
  than `1,000` characters, and on iOS active IME marked-text composition—does
  not travel: it fades in where it lands while the transcript moves (`composer`
  timing).
- Dragging the transcript hands it back to the reader at once. With reduced
  motion, the message and transcript settle immediately in place.

On Android the top of the open composer lifts with the text before moving
sideways. Its opaque fill narrows to the message width. A short curve of the
same color joins the two edges as they part, then pinches away within a
32 dp gap. The text keeps its size and gains room for new lines before the
bubble narrows. The toolbar stays clear. A compact composer has no separate
text row, so only the message lifts. A scrolled draft lifts from the text
in view, both for a single line scrolled sideways and for a multiline draft
that wraps into fewer lines in a wider bubble. In a short window, the
single-line editor shows line breaks as spaces. The bubble restores those
breaks as it opens, before it lands. When the line wraps, horizontal scrolling
ends. A wider bubble reveals the final lines as it opens. When wrapping stays
the same, the text follows the reading edge, including the right edge in
right-to-left layouts.

The `Sending…` mark, and the matching screen-reader state, appear only when a
message is still unconfirmed after `2s`.

## Streaming

Streamed text is published at most every `120ms` on both platforms, and a
layout pass that has started always finishes and is shown. The transcript
follows the growth directly without its own animation.

## In-place transitions

- **Jump to the latest message:** On Android, the transcript glides to its end
  over `250ms` (`transition`), starting one screen above the end from more than
  eight rows back so a long chat does not rush past. On iOS, the transcript uses
  native animated scrolling (jumping immediately under Reduce Motion).
- **Share chrome, workflow tabs, and search categories (Android):** `150ms`
  opacity transition with stable layout (decelerating entry / accelerating exit
  for share chrome, where departing chrome yields input/focus immediately;
  `press` ease-out fading incoming content from `70%` to `100%` for workflow
  tabs and search categories). Same-category search typing updates directly.
- **Previews (Android):** Previews and levels inside a preview (archive
  entries, database tables, linked documents, diagrams, full code) all use the
  standard `360ms` horizontal page slide-over (`page`, `(0.35, 0, 0.1, 1)`) and
  predictive Back. Details are in
  [Artifacts and viewers](../features/artifacts.md). Wide search detail
  selection and wide-pane expand/collapse update directly in place. (iOS uses
  native sheet presentation and navigation push inside previews.)
- **Live same-chat title updates (Android):** In the conversation app bar and
  mounted chat rows, use a `200ms` vertical shared-axis crossfade (outgoing
  fades out over `75ms` accelerating while drifting up up to `5dp`, capped at
  one-third of line height; incoming fades in over `150ms` after a `40ms` delay
  decelerating from the same offset). Snap container size, hide outgoing
  semantics, and settle directly on chat switches, resize, or reduced motion.
- **Anchored menus (Android):** Scale and fade from the anchor-relative
  transform origin using Material 3's standard motion scheme; retain outgoing
  items visually without flashing disabled styling while dropping touch, focus,
  Back, and accessibility immediately on dismissal, and drop immediately if the
  screen leaves the foreground. (iOS uses system menus.)
- **Composer suggestion popups (`/` workflows and `@` mentions, Android):**
  Share one non-focusable popup host animating over `150ms` (`press` ease-out
  for both entry and exit): `0%` ↔ `100%` fade, `96%` ↔ `100%` scale around
  bottom center, and `6dp` upward lift within the `8dp` gap above the composer.
  Query updates and `/` ↔ `@` switches replace rows in place; dismissal drops
  interaction/accessibility immediately and reverses cleanly if reopened.

### Live transcript motion

At the end of a settled transcript, new sends, replies, triggers, activity, and
completion rows enter smoothly (on Android, `150ms` decelerating with a `10dp`
upward lift; `200ms` standard easing for existing rows shifting to make room
outside streaming; direct placement during streaming, initial open, chat
switch, resume, resize, or reduced motion). Keep the Okou avatar steady when an
activity row hands off to the first reply. Opening or closing earlier turn work
unfolds under its summary with `disclosure` motion while the summary stays
anchored, snapping under reduced motion.

## Adaptive panel transitions

- **Android:**
  - **Nested panel levels** (such as `Add to chat` sub-panels and batch mail
    draft drill-down): Use a `200ms` horizontal shared-axis transition (`20dp`
    translation with standard easing, `72ms` accelerating fade-out, `128ms`
    decelerating fade-in, RTL-mirrored, reversible on interruption).
    - Only the active level receives touch, focus, accessibility, and Snackbar
      feedback; departing headers render without interactive controls or
      semantics.
    - Keep a `48dp` minimum header height at every depth. When Back appears or
      disappears across levels, slide/fade the entire header row with the body
      (clipped to the outer panel surface); when both levels show Back, keep
      Back stationary and clip only the transitioning title beside it. Keep
      compact full-screen Back visible throughout. If the header must scroll
      with body content, replace header and body in place.
  - **Same-level substeps and height changes:** Replace same-level content in
    place without horizontal translation and animate necessary height changes
    while anchoring the bottom sheet or centered dialog outer frame (without
    prematurely clipping departing content on frame 1 when no pinned footer is
    active). Full-screen compact panels keep window bounds; zero animation
    scale settles immediately.
- **iOS:** Nested sheet destinations push inside a native navigation stack
  while preserving the sheet's detent until dragged or scrolled to full height.
