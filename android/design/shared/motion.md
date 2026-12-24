# Motion

## Timing, curves, and reduced motion

Every animation reads the shared mobile motion token set (see
[Android Design System](../../../docs/android/android-design-system.md#typography-layout-and-motion)).
Navigation, sheets, the keyboard, and system choosers keep the platform's
transitions. Update background refreshes, progress numbers, and same-size
states in place without motion.

| Token        | Timing                                                    | Standard use                                                                          |
| ------------ | --------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| `press`      | `150ms` ease-out                                          | Presses, tints, fades, badges, share chrome, tabs, search categories, composer popups |
| `transition` | `250ms` ease-in-out                                       | Content that moves or changes, the jump to the latest message, grouped-page grounds   |
| `disclosure` | Spring, `0.35s` response, no bounce                       | Unfolding: Projects, cards, inline details and any height that follows its content    |
| `composer`   | `220ms` ease-in-out                                       | The composer opening and folding                                                      |
| `send`       | `200ms`, `(0.2, 0.4, 0.4, 1)`                             | A sent message traveling to its bubble                                                |
| `dock`       | Spring, `0.38s` response, `86%` damped                    | The For you deck docking                                                              |
| `page`       | `360ms`, `(0.35, 0, 0.1, 1)`                              | A page sliding in or out                                                              |
| Page chrome  | `250ms`, titles and panel levels `200ms`; standard easing | Previews, in-place header search, title crossfade, sheet levels      |
| `holdReveal` | `400ms`                                                   | The hold-to-talk panel opening from its button                                        |

Page chrome is Android's own: standard easing is `(0.2, 0, 0, 1)`, decelerating
entry `(0, 0, 0, 1)`, and accelerating exit `(0.3, 0, 1, 1)`. The new-chat
greeting's words take `720ms` each and start `70ms` apart, the skeleton shimmer
runs a `1.6s` cycle, and the working spinner turns once per second.

A movement with several parts runs on one progress value that every part reads;
parallel animations with the same duration still drift apart.

- **Working spinner:** A `14dp` `Running` arc over `28%` of a circle on a `20%`
  track of the same blue, one turn per second. All visible spinners turn in
  phase on one shared frame clock.
- **Skeleton shimmer:** Every skeleton block reads one clock and draws one soft
  band of the page's ground, slanted `12°`, in window coordinates, so separate
  blocks shimmer as one every `1.6s`.

- **Continuity and anchoring:** Always reverse interrupted animations from
  their current visible value. Reflow window or pane resizes immediately in
  place. When user-driven content changes height (supporting text, Snackbars,
  panel substeps), anchor the outer bottom sheet, centered dialog, or Snackbar
  edge while keeping animated content top-aligned inside its changing bounds.
- **Reduced motion (zero animation scale):** Apply all final states, positions,
  and heights immediately while preserving scroll anchors, focus, gesture
  tracking, and static status indicators. Indeterminate circular progress
  renders as a static three-quarter `Primary` arc; the working spinner holds
  still as a `70%` arc from the top; skeletons stop travelling and breathe
  between `100%` and `70%` opacity over `2s`; elapsed-time loading thresholds
  (`250ms`) still run normally.

## Page transitions and predictive Back

Primary page pushes/pops and secondary drill-downs use a symmetric **`360ms`
full-width opaque horizontal slide-over with `25%` underlay parallax**:

- **Push:** Slide the opaque entering page across `100%` of the viewport width
  from end to start with a `16dp` leading-edge shadow (peaking at `14%` black
  and clearing at rest), while parallaxing the departing underlay `25%` toward
  start under a darkening scrim (`0%` → `12%` black).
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
  linearly away from the swipe edge while parallaxing the live underlying page
  `25%` in the same direction as the `12%` scrim lifts. Skip drawing the
  underlay and scrim until drag progress is non-zero. On release, finish from
  current progress; on cancel, rewind smoothly to rest. Edge-free Back presses
  (such as 3-button navigation) and Back started during a settling transition
  skip predictive drag and run the standard `360ms` slide-over pop. The slide
  starts once the entering page has drawn two frames and then advances by at
  most `24ms` per drawn frame, so a heavy page arrives a little later instead of
  skipping its motion.

See [Back and
restoration](layout-and-navigation.md#back-stack-and-live-predictive-previews)
for live-underlay side-effect deferral and guarded Back routes.

## Sending a message

The text the reader typed becomes the message. One `send` progress drives all
of it:

- The text leaves the composer from where it was drawn and travels to its
  bubble. Its frame, wrap width and size move together, and the bubble's fill
  is complete halfway. The bubble itself stays empty until the text lands.
- The transcript moves up under it to its new end, and the composer folds
  behind it. A reader far up in the chat first returns to just above the new
  message, so the travel is always short.
- The activity line keeps its place and fades in over `160ms` after landing.
- A message with files, quotes or mentions, a voice clip, or more than `1,000`
  characters does not travel: it fades in where it lands while the transcript
  moves (`composer` timing).
- Dragging the transcript hands it back to the reader at once. With reduced
  motion the message and the transcript are simply in place.

The `Sending…` mark, and the state TalkBack reads, appear only when a message is
still unconfirmed after `2s`.

## Streaming

Streamed text is published at most every `120ms`, and a layout pass that has
started always finishes and is shown. The transcript follows the growth directly,
without its own animation.

## In-place transitions

- **Share chrome, workflow tabs, and search categories:** `150ms` opacity
  transition with stable layout (decelerating entry / accelerating exit for
  share chrome; standard easing for tabs and categories; departing share chrome
  yields input/focus immediately). Same-category search typing updates directly.
- **Jump to the latest message:** The transcript glides to its end over `250ms`
  (`transition`). From more than eight rows back it starts one screen above the
  end, so a long chat does not rush past.
- **Previews:** Every preview rises from the bottom over `250ms` with standard
  easing, leaves the same way, and can be pulled down to dismiss; the system
  back swipe still moves it sideways. Levels inside a preview (an archive
  entry, a database table, the full code) use the page slide-over. Details are
  in [Artifacts and viewers](../features/artifacts.md). Wide search
  detail selection and wide-pane expand/collapse update directly in place.
- **Live same-chat title updates:** In the conversation app bar and mounted
  chat rows, use a `200ms` vertical shared-axis crossfade (outgoing fades out
  over `75ms` accelerating while drifting up up to `5dp`, capped at one-third
  of line height; incoming fades in over `150ms` after a `40ms` delay
  decelerating from the same offset). Snap container size, hide outgoing
  semantics, and settle directly on chat switches, resize, or reduced motion.
- **Anchored menus:** Scale and fade from the anchor-relative transform origin
  using Material 3's standard motion scheme; retain outgoing items visually
  without flashing disabled styling while dropping touch, focus, Back, and
  accessibility immediately on dismissal, and drop immediately if the screen
  leaves the foreground.
- **Composer suggestion popups (`/` workflows and `@` mentions):** Share one
  non-focusable popup host animating over `150ms` (decelerating entry,
  accelerating exit): `0%` ↔ `100%` fade, `96%` ↔ `100%` scale around bottom
  center, and `6dp` upward lift within the `8dp` gap above the composer. Query
  updates and `/` ↔ `@` switches replace rows in place; dismissal drops
  interaction/accessibility immediately and reverses cleanly if reopened.

## Adaptive panel transitions

- **Nested panel levels** (such as Chat options sub-panels and batch mail
  draft drill-down): Use a `200ms` horizontal shared-axis transition (`20dp`
  translation with standard easing, `72ms` accelerating fade-out, `128ms`
  decelerating fade-in, RTL-mirrored, reversible on interruption).
  - Only the active level receives touch, focus, accessibility, and Snackbar
    feedback; departing headers render without interactive controls or
    semantics.
  - Keep a `48dp` minimum header height at every depth. When Back appears or
    disappears across levels, slide/fade the entire header row with the body
    (clipped to the outer panel surface); when both levels show Back, keep Back
    stationary and clip only the transitioning title beside it. Keep compact
    full-screen Back visible throughout. If the header must scroll with body
    content, replace header and body in place.
- **Same-level substeps and height changes:** Replace same-level content in
  place without horizontal translation and animate necessary height changes
  while anchoring the bottom sheet or centered dialog outer frame (without
  prematurely clipping departing content on frame 1 when no pinned footer is
  active). Full-screen compact panels keep window bounds; zero animation scale
  settles immediately.
