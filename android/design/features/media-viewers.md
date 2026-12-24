# Media viewers

Catalog, preview framing, continuous browsing, unified Find, and quoting live
in [Artifacts](artifacts.md). Document, code, diff, archive, and database
viewers live in [Document viewers](document-viewers.md).

All media viewers reuse the application-owned
[disposable media cache](../../../mobile/design/shared/state-and-feedback.md#data-patterns)
(ignoring rotating URL signatures while honoring canonical file versions and
access revocation) and the
[full-screen media skeleton](../../../mobile/design/shared/state-and-feedback.md#full-screen-media-skeletons).

## Image viewer

- **Stage:** `0dp` fit padding below the `64dp` toolbar (`Surface` background,
  `0dp` image corners/elevation, clipped zoom). Uses the [preview
  transition](../../../mobile/design/shared/motion.md) every preview has; wide expand/collapse
  reflows in place. Never overlay `Preview only` on the image stage; report
  restricted access inside `Image details` so the full fitted image stays
  unobstructed.
- **States:** Show accessible thumbnail immediately while upgrading to the
  original (preserving zoom/viewpoint); without a thumbnail, show the `250ms`
  shimmering skeleton (`Loading image…` with animations off). Terminal failure
  retains any thumbnail with a bottom `FloatingControl`
  `Couldn’t load image` pill (or the shared load-failure state without thumbnail).
  Confirmed expiry/deletion/revocation shows `Image unavailable` and removes
  original-dependent actions while retaining Back and paging.
  For a failed [sent image attachment](conversation.md#sent-attachments),
  offer `Try again` on the settled page, including after process restoration.
  Recheck access to the same file before restoring the image and actions.
- **Animated images:** OS-supported animated images (multi-frame GIF, Animated
  WebP, Animated HEIF, and other platform-supported animated formats) decode
  and play automatically on the active page using their encoded loop count,
  with no playback control bar. Keep animation playing while zoomed instead of
  replacing playback with static tiles, pause when the screen is not active,
  and hold static frame 0 on adjacent pager pages or whenever reduced motion is
  enabled.
- **Gestures & accessibility:** Native double-tap zoom/fit, pinch, pan, and
  inertia (image owns pan while zoomed; pager owns swipe at fit); preserve zoom
  point across expand/rotate. Provide TalkBack custom actions (`Zoom in`,
  `Zoom out`, `Fit image`, pan directions, adjacent pages) and keyboard arrow
  paging/panning.
- **Image details:** On the settled image, place `Image details` (`info`) first
  in the [action menu](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs).
  Open the shared adaptive panel with the filename and scrollable
  [read-only detail cards](../../../mobile/design/shared/components.md#read-only-detail-cards).
  Allow inspection in preview-only mode without granting export. Dismiss back
  to the same image, zoom, and position, restoring keyboard focus to the menu
  trigger. Keep details open when a sent attachment switches from its local
  copy to the same uploaded original; close on page change, file replacement,
  or loss of access.
  - _Basic information:_ Original pixel dimensions in viewing orientation,
    pixel count, file format, file size (exact byte count alongside rounded
    size; extracted size for archive entries), image type, known color space,
    `Play count` when known (including first play, or `Infinite`), and `Access`
    (`Preview only`) when download/export is restricted. A
    single-frame GIF is static; reduced motion does not change image type. For
    SVG, show `No fixed resolution` even when a raster cover is rendered.
  - _Capture information:_ Recorded capture time and offset, camera, lens,
    aperture, shutter speed, ISO, focal length, 35 mm equivalent, exposure
    compensation, white balance, and flash.
  - _Location & Other information:_ Embedded coordinates/altitude, software,
    artist, and copyright only (never request device location or display owner
    IDs or serial numbers).
  - Omit missing optional values and empty groups (omitting the group heading
    when only Basic information is present). Read details on demand from the
    current original; keep known fields if metadata is unreadable. If only a
    thumbnail is available or the original is not an identifiable image,
    explain that original image details are unavailable without substituting
    preview dimensions while still showing `Access: Preview only` when
    restricted.

## Video and audio playback

- **Full-screen video viewer:** Hosts videos and video avatars (`Avatar` rows
  keep their label and `videocam` icon) with `0dp` stage padding above a
  reserved bottom Material 3 control bar (keeping portrait and landscape frames
  unobscured, a known poster visible from opening until the first frame under
  the shared play mark, `16:9` `250ms` shimmering skeleton `Loading video…` on
  cold reads; `Video unavailable` / `Source unavailable` /
  `Couldn’t load preview` on errors). Keep restricted `Preview only` status in
  `Details` rather than overlaying the video frame.
- **Shared playback bar (video & audio):** Play/Pause (`play` / `pause`,
  replaying from start after completion), scrubbing progress slider (without
  triggering pager swipes), tabular elapsed/total time, playback speed
  selector, and player-level mute (`volume-2` / `volume-x`). Ring Play/Pause
  with a circular spinner after `250ms` of buffering instead of swapping the
  bar out.
  - _Playback speed:_ A `TextButton` (`labelLarge` with tabular digits, at least
    `48 × 48dp` target) shows the active rate (`0.5x`, `0.75x`, `1x`, `1.25x`,
    `1.5x`, `2x`) and opens the shared anchored action menu with radio selection
    (`1x` labeled `Normal`, trailing `check`) while preserving pitch. Uses
    `OnSurfaceVariant` at `1x`, and `OnSurface` with a SemiBold weight when
    another rate is active, never the brand amber. - _Mute:_ A standard
    `IconButton` toggles player-level mute without changing system volume. When
    resolved tracks have no audio track, keep the button in place as a disabled
    `volume-x` control announcing `No audio track`.
  - _Responsive layout:_ Single-row bar when width leaves `>= 160dp` for the
    progress slider; two-row bar on portrait phones (full-width slider above
    controls); dedicated time row below controls on narrow/large-font layouts
    (such as `320dp` at `200%`). Measure layout mode from reserved time and
    speed widths so mounting or buffering never jumps bar height.
- **Playback lifecycle:** Inline/attachment video tiles start playing
  immediately on tap; catalog, search, resource, card, swiped-neighbor, and
  foreground-resumed videos open paused on the poster without fetching remote
  video bytes until Play. Speed and mute controls stay usable before Play.
  Pause automatically on audio focus loss, headphone disconnect, page swipe, or
  backgrounding; keep one active player on the settled page and preserve
  per-item visit position, speed, and mute across pager swipes, configuration
  changes, and URL renewal (resetting on a fresh preview visit without leaking
  mute across items). Block input to the entire bar during a swipe. Keep using
  the current playback and track state, including when the player pauses or
  finishes loading. Release a departing player on schedule.

## PDF viewer

Render PDFs natively inside the full-screen viewer with vertical multi-page
scroll, pinch/double-tap zoom, pan, text selection, fast-scroll page scrubber,
and password unlocking (disabling form filling and image selection). Keep
restricted `Preview only` status in `Details` rather than overlaying PDF pages.

- **States:** Cold remote reads use a `3:4` `250ms` shimmering skeleton
  (`Loading PDF…`); terminal errors show centered `Couldn’t load PDF`,
  `Couldn’t open PDF`, `Source unavailable`, `PDF unavailable`, or `You don’t
have access to this artifact` with the shared failure actions. Lock pager swipe
  and arrow paging while zoomed, selecting text, or displaying a PDF dialog.
- **Passwords & links:** Prompt for locked PDFs via the shared confirmation
  dialog with masked input and visibility toggle
  (`Incorrect password. Try again.` inline; cancelling shows the preview empty
  state with the `lock` glyph and an outline `Unlock` action; devices without
  platform support show
  `Password-protected PDFs aren’t supported on this device`). Confirm validated
  web/email links behind an `Open link?` dialog before handing off externally.

## Presentation viewer

Render hosted HTML presentations full-viewport (`0dp` stage padding, `16:9`
`250ms` shimmering skeleton `Loading preview…`, isolated HTTPS presentation origin
with no app tokens or native bridge, same-origin navigation only, deferred
activation behind overlays, scroll preservation across refreshes). File-backed
`.pptx` files use the standard summary fallback card. Place `Open in browser`
in the toolbar (opening the authorized preview URL in Custom Tabs and
restoring focus to it on return). Report refresh failures while a
slide deck remains visible in a bottom `FloatingControl` pill. Hand off
horizontal swipes to the pager only at horizontal scroll edges (keeping
vertical scroll and pinch zoom inside the presentation).

If the viewer receives a certificate warning, even for an embedded resource,
cancel the load and show `Couldn’t load preview` immediately. Do not offer a
bypass or automatically retry on resume. A new authorization received after
the failure can reload the same URL.

## Verification

- Verify Image viewer zoom/pan/TalkBack custom actions, animated playback vs.
  reduced-motion frame 0, full-stage unobstructed display for preview-only
  images (with no on-canvas `Preview only` overlay), and `Image details` across
  full/partial metadata, `Access: Preview only`, SVG, and unavailable originals.
- Verify video paused-on-entry vs. immediate inline Play, speed menu
  (`0.5x–2x`), player-level mute (including `No audio track`), single-row /
  two-row / `320dp` `200%` control-bar reflow, and restricted `Preview only`
  status kept inside `Details` without overlaying the video canvas.
- Verify PDF password unlocking, link confirmation, pager locking, and
  restricted `Preview only` status kept inside `Details` without overlaying PDF
  pages; verify hosted presentation isolation and shimmering vs. reduced-motion
  media skeletons.
- Verify a certificate error alone ends presentation loading and a later
  authorized preview remains usable if the previous load reports more errors.
