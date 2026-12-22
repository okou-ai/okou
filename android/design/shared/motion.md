# Motion

## Timing, curves, and reduced motion

Use Material 3's standard motion scheme together with
platform navigation, IME, and system chooser transitions. Update background
refreshes, progress numbers, and same-size states in place without motion.

| Tier     | Duration | Standard use                                                                       |
| -------- | -------- | ---------------------------------------------------------------------------------- |
| Short3   | `150ms`  | Share chrome, workflow tabs, search categories, composer popups, fade-ins, badges  |
| Short4   | `200ms`  | Image viewer open/close, live chat title crossfade, adaptive panel depth shift     |
| Medium1  | `250ms`  | Primary & secondary page slide-over, Home ↔ Search toolbar morph, Project expand  |
| Medium4  | `400ms`  | Voice hold circular reveal (fast-out-slow-in `(0.4, 0, 0.2, 1)`)                   |

Standard easing is `(0.2, 0, 0, 1)`, decelerating entry `(0, 0, 0, 1)`, and
accelerating exit `(0.3, 0, 1, 1)`.

- **Continuity and anchoring:** Always reverse interrupted animations from
  their current visible value. Reflow window or pane resizes immediately in
  place. When user-driven content changes height (supporting text, Snackbars,
  panel substeps), anchor the outer bottom sheet, centered dialog, or Snackbar
  edge while keeping animated content top-aligned inside its changing bounds.
- **Reduced motion (zero animation scale):** Apply all final states, positions,
  and heights immediately while preserving scroll anchors, focus, gesture
  tracking, and static status indicators. Indeterminate circular progress
  renders as a static three-quarter `Primary` arc; elapsed-time loading
  thresholds (`250ms`) still run normally.

## Page transitions and predictive Back

Primary page pushes/pops and secondary drill-downs use a symmetric **`250ms`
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
  skip predictive drag and run the standard `250ms` slide-over pop.

See [Back and restoration](layout-and-navigation.md#back-stack-and-live-predictive-previews)
for live-underlay side-effect deferral and guarded Back routes.

## In-place transitions

- **Share chrome, workflow tabs, and search categories:** `150ms` opacity
  transition with stable layout (decelerating entry / accelerating exit for
  share chrome; standard easing for tabs and categories; departing share chrome
  yields input/focus immediately). Same-category search typing and Home list
  filters update directly.
- **Image viewer routes:** `200ms` standard-easing fade over the stationary
  source with subtle `98%` → `100%` center scale on open (reversing on ordinary
  close; preserving predictive Back when gesture-driven). Wide search detail
  selection and wide-pane expand/collapse update directly in place.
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
