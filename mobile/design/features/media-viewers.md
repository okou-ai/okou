# Media viewers

Catalog, preview framing, continuous browsing, unified Find, and quoting live in
[Artifacts](artifacts.md). Document, code, diff, archive, and database viewers
live in [Document viewers](document-viewers.md).

Both Android and iOS fetch signed media without app credentials or shared
cookies, reuse an application-owned
[disposable media cache](../shared/state-and-feedback.md#data-patterns)
(ignoring rotating URL signatures while honoring canonical file versions and
access revocation), and keep restricted `Preview only` status off the media
canvas. While waiting for media to load, Android uses
[full-screen media skeletons](../shared/state-and-feedback.md#full-screen-media-skeletons),
whereas iOS shows a quiet loading indicator (`Loading result…` for images,
audio, and PDFs, `Loading page…` over hosted web previews, or a centered
spinner on the video and image-pager stages).

## Image viewer

Both Android and iOS show any available thumbnail immediately while upgrading to
the original, support pinch-to-zoom, pan, and double-tap zoom/fit (`1x ↔ 3x`,
maximum zoom `>= 4x`), let a zoomed image own pan ahead of horizontal paging,
expose accessible `Zoom in` and `Zoom out` actions, render animated and
oversized (`> 16 MP`) images safely within memory limits, and never draw an
on-canvas `Preview only` overlay over the image.

### Platform differences (Image viewer)

- **Android:**
  - **Stage:** `0dp` fit padding below the `64dp` toolbar (`Surface` background,
    `0dp` image corners/elevation, clipped zoom). Uses the
    [preview transition](../shared/motion.md) every preview has; wide
    expand/collapse reflows in place. Report restricted access inside
    `Image details` so the full fitted image stays unobstructed.
  - **States:** Show accessible thumbnail immediately while upgrading to the
    original (preserving zoom/viewpoint); without a thumbnail, show the `250ms`
    shimmering skeleton (`Loading image…` with animations off). Terminal failure
    retains any thumbnail with a bottom `FloatingControl` `Couldn’t load image`
    pill (or the shared load-failure state without thumbnail). Confirmed
    expiry/deletion/revocation shows `Image unavailable` and removes
    original-dependent actions while retaining Back and paging. For a failed
    [sent image attachment](conversation.md#sent-attachments), offer `Try again`
    on the settled page, including after process restoration. Recheck access to
    the same file before restoring the image and actions.
  - **Animated images:** OS-supported animated images (multi-frame GIF, Animated
    WebP, Animated HEIF, and other platform-supported animated formats) decode
    and play automatically on the active page using their encoded loop count,
    with no playback control bar. Keep animation playing while zoomed instead of
    replacing playback with static tiles, pause when the screen is not active,
    and hold static frame 0 on adjacent pager pages or whenever reduced motion
    is enabled.
  - **Gestures & accessibility:** Native double-tap zoom/fit, pinch, pan, and
    inertia (image owns pan while zoomed; pager owns swipe at fit); preserve
    zoom point across expand/rotate. Provide TalkBack custom actions (`Zoom in`,
    `Zoom out`, `Fit image`, pan directions, adjacent pages) and keyboard arrow
    paging/panning.
  - **Image details:** On the settled image, place `Image details` (`info`)
    first in the
    [action menu](../shared/components.md#menus-panels-and-confirmation-dialogs).
    Open the shared adaptive panel with the filename and scrollable
    [read-only detail cards](../shared/components.md#read-only-detail-cards).
    Allow inspection in preview-only mode without granting export. Dismiss back
    to the same image, zoom, and position, restoring keyboard focus to the menu
    trigger. Keep details open when a sent attachment switches from its local
    copy to the same uploaded original; close on page change, file replacement,
    or loss of access.
    - _Basic information:_ Original pixel dimensions in viewing orientation,
      pixel count, file format, file size (exact byte count alongside rounded
      size; extracted size for archive entries), image type, known color space,
      `Play count` when known (including first play, or `Infinite`), and
      `Access` (`Preview only`) when download/export is restricted. A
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
- **iOS:**
  - Renders standard static images (`<= 16 MP`) in a native scroll zoom stage
    (`1x ↔ 3x` double-tap, max `>= 4x`, VoiceOver custom actions `Zoom in` and
    `Zoom out` with label `"Image. Pinch to zoom, or double tap."`).
  - Routes oversized (`> 16 MP`), animated (GIF, APNG, WebP, HEIF), and SVG
    images into an isolated, script-free local web view restricted to that
    single local image with no network access, so the platform web engine tiles
    large originals and plays animations safely without allocating a full bitmap
    in app memory.
  - Terminal failures replace the stage with the full-screen
    `"Unable to open result"` empty state and `"Retry"` rather than retaining
    the thumbnail under a bottom error pill. Preview-only images support
    full-screen viewing and zoom without exposing the original for export.
  - `Image details`, Reduced Motion frame-0 holding, and TalkBack pan/fit/page
    custom actions are currently Android-only.

## Video and audio playback

Both Android and iOS show video poster thumbnails on in-chat cards and tiles,
pause automatically on view disappearance or backgrounding, fetch signed media
without app credentials or cookies, and keep any `Preview only` restriction off
the video stage.

### Platform differences (Video and audio playback)

- **Android:**
  - **Full-screen video viewer:** Hosts videos and video avatars (`Avatar` rows
    keep their label and `video` icon) with `0dp` stage padding above a
    reserved bottom Material 3 control bar (keeping portrait and landscape
    frames unobscured, a known poster visible from opening until the first frame
    under the shared play mark, `16:9` `250ms` shimmering skeleton
    `Loading video…` on cold reads; `Video unavailable` / `Source unavailable` /
    `Couldn’t load preview` on errors). Keep restricted `Preview only` status in
    `Details` rather than overlaying the video frame.
  - **Shared playback bar (video & audio):** Play/Pause (`play` / `pause`,
    replaying from start after completion), scrubbing progress slider (without
    triggering pager swipes), tabular elapsed/total time, playback speed
    selector, and player-level mute (`volume-2` / `volume-x`). Ring Play/Pause
    with a circular spinner after `250ms` of buffering instead of swapping the
    bar out.
    - _Playback speed:_ A `TextButton` (`labelLarge` with tabular digits, at
      least `48 × 48dp` target) shows the active rate (`0.5x`, `0.75x`, `1x`,
      `1.25x`, `1.5x`, `2x`) and opens the shared anchored action menu with
      radio selection (`1x` labeled `Normal`, trailing `check`) while preserving
      pitch. Uses `OnSurfaceVariant` at `1x`, and `OnSurface` with a SemiBold
      weight when another rate is active, never the brand amber.
    - _Mute:_ A standard `IconButton` toggles player-level mute without changing
      system volume. When resolved tracks have no audio track, keep the button
      in place as a disabled `volume-x` control announcing `No audio track`.
    - _Responsive layout:_ Single-row bar when width leaves `>= 160dp` for the
      progress slider; two-row bar on portrait phones (full-width slider above
      controls); dedicated time row below controls on narrow/large-font layouts
      (such as `320dp` at `200%`). Reserve space for hour-format elapsed and
      total time and the widest speed label at the current text scale from
      first display. Keep the time slot empty until the duration is known.
      Mounting, buffering and duration discovery keep the slider, controls
      and video frame in place.
  - **Playback lifecycle:** Inline/attachment video tiles start playing
    immediately on tap; catalog, search, resource, card, swiped-neighbor, and
    foreground-resumed videos open paused on the poster without fetching remote
    video bytes until Play. Speed and mute controls stay usable before Play.
    Pause automatically on audio focus loss, headphone disconnect, page swipe,
    or backgrounding; keep one active player on the settled page and preserve
    per-item visit position, speed, and mute across pager swipes, configuration
    changes, and URL renewal (resetting on a fresh preview visit without leaking
    mute across items). If a staged audio or video file fails to play, switch
    to the same attachment's available stream at the current position, speed,
    and mute setting. Continue only if playback is still requested on the
    active page. Block input to the entire bar during a swipe. Keep using
    the current playback and track state, including when the player pauses or
    finishes loading. Release a departing player on schedule.
- **iOS:**
  - Uses the native system media player (supporting system fullscreen, Picture
    in Picture, AirPlay, scrubbing, and native playback-speed selection).
  - Video previews show a centered spinner while resolving and autoplay on
    entry (without a poster stage before playback, and hiding toolbar
    download/share when `Preview only` disallows download), while audio
    previews start paused. Starting
    playback claims the shared playback audio session so Silent Mode does not
    mute output; if another call or recording blocks the audio session, playback
    pauses and shows a retryable error banner:
    `"Audio is unavailable right now. End any call or recording in another app, then try again."`.
    Load or playback failures show `"Unable to open result"` with `"Retry"`.
  - Paused-on-entry non-inline videos, custom `No audio track` control state,
    and per-item playback memory across swipes are currently Android-only.

## PDF viewer

Both Android and iOS render PDFs natively in-app with multi-page vertical
scroll, pinch/double-tap zoom, pan, text selection, and password unlocking,
without overlaying `Preview only` on PDF pages.

### Platform differences (PDF viewer)

- **Android:**
  - Renders PDFs natively inside the full-screen viewer with vertical multi-page
    scroll, pinch/double-tap zoom, pan, text selection, fast-scroll page
    scrubber, and password unlocking (disabling form filling and image
    selection). Keep restricted `Preview only` status in `Details` rather than
    overlaying PDF pages.
  - **States:** Cold remote reads use a `3:4` `250ms` shimmering skeleton
    (`Loading PDF…`); terminal errors show centered `Couldn’t load PDF`,
    `Couldn’t open PDF`, `Source unavailable`, `PDF unavailable`, or
    `You don’t have access to this artifact` with the shared failure actions.
    Lock pager swipe and arrow paging while zoomed, selecting text, or
    displaying a PDF dialog.
  - **Passwords & links:** Prompt for locked PDFs via the shared confirmation
    dialog with masked input and visibility toggle
    and show `Incorrect password. Try again.` inline. Allow cancellation
    even while checking the password. Keep the preview locked with the
    `lock` glyph and a tonal `Unlock` action after cancellation. Devices
    without platform support show
    `Password-protected PDFs aren’t supported on this device`. Confirm
    validated web/email links behind an `Open link?` dialog before handing off
    externally.
  - Supports unified in-preview [Find](artifacts.md#find-and-filter-in-previews)
    and text-selection [Quote](artifacts.md#text-selection-quoting-into-chat).
- **iOS:**
  - Renders PDFs (both top-level artifacts and extracted ZIP PDF entries) inside
    native **Quick Look**, which owns multi-page scrolling, zoom, text
    selection, password entry, thumbnail scrubber, and link handling directly.
  - Preview-only PDFs use the same viewer without the file sharing action.
    Custom `3:4` skeletons, unified in-preview Find, text-selection `Quote`,
    and custom `Open link?` confirmation dialogs are currently Android-only.

## Presentation viewer

Both Android and iOS render hosted HTML presentations and hosted websites in an
isolated ephemeral HTTPS web viewer with no app tokens, cookies, or native
bridge, restricting in-view navigation to the content's own origin and handing
user-activated external links off to the system browser.

### Platform differences (Presentation viewer)

- **Android:**
  - Renders both hosted HTML presentations and hosted websites full-viewport
    (`0dp` stage padding, `16:9` `250ms` shimmering skeleton `Loading preview…`,
    isolated HTTPS content origin with no app tokens or native bridge,
    same-origin navigation in-view, user-activated external `http`/`https` and
    `mailto:` links handed off to Custom Tabs / mail apps without entering the
    authenticated web view, deferred activation behind overlays, scroll
    preservation across refreshes). If a handoff fails, keep the page visible
    and show the [link error](../shared/layout-and-navigation.md#external-links)
    in the preview Snackbar.
  - File-backed `.pptx` files use the standard summary fallback card.
  - Places `Open in browser` in the toolbar (opening the authorized preview URL
    in Custom Tabs and restoring focus to it on return). Reports refresh
    failures while a hosted page remains visible in a bottom `FloatingControl`
    pill. Hands off horizontal swipes to the pager only at horizontal scroll
    edges (keeping vertical scroll and pinch zoom inside the hosted web view).
  - If the viewer receives a certificate warning, even for an embedded resource,
    cancel the load and show `Couldn’t load preview` immediately. Do not offer a
    bypass or automatically retry on resume. A new authorization received after
    the failure can reload the same URL.
- **iOS:**
  - Uses the same isolated non-persistent web viewer (no app tokens, cookies,
    or native bridge; web inspector disabled; inline media playback enabled;
    same-origin navigation only; user-tapped `http`/`https`/`mailto` links hand
    off to the system browser) for **both** hosted HTML presentations and hosted
    websites.
  - Overlays a floating `"Loading page…"` capsule while loading, automatically
    renews an expired signed HTML preview URL once on authorization failure or
    expiry before showing an inline retryable error row, places
    `Share website link` (`share`) in the toolbar for hosted and published site
    URLs (file, reference, and published HTML presentations use the file
    download/share action instead), and offers `"Open in browser"` alongside
    `"Retry"` on hosted-site resolution failure (in-webview HTTP/navigation
    failures show the inline `"Retry"` error row).
  - File-backed `.pptx` files open in native **Quick Look** rather than a
    fallback summary card.

## Verification

- Verify immediate thumbnail-to-original image upgrade, pinch/pan/double-tap
  (`1x ↔ 3x`, max `>= 4x`), zoomed-pan priority over paging, accessible
  `Zoom in`/`Zoom out`, memory-safe animated and `> 16 MP` rendering,
  credential/cookie-free signed media transport, auto-pause on disappear, no
  on-canvas `Preview only` overlay where preview-only playback is supported,
  and isolated ephemeral HTTPS web viewing on both platforms.
- On Android:
  - Verify Image viewer zoom/pan/TalkBack custom actions, animated playback vs.
    reduced-motion frame 0, full-stage unobstructed display for preview-only
    images, and `Image details` across full/partial metadata,
    `Access: Preview only`, SVG, and unavailable originals.
  - Verify video paused-on-entry vs. immediate inline Play, speed menu
    (`0.5x–2x`), player-level mute (including `No audio track`), single-row /
    two-row / `320dp` `200%` control-bar reflow, and restricted `Preview only`
    status kept inside `Details` without overlaying the video canvas.
  - At a fixed `480dp` width, check both short and hour-long videos before
    Play, during buffering and once the duration appears. Repeat with large
    text at `320dp`. Verify the [page count](artifacts.md#continuous-browsing)
    clears the full bar in each state.
  - Verify a staged read failure before the first frame and during playback.
    The stream continues with one active player and stays paused after Pause,
    a swipe, or backgrounding.
  - Cancel a pending PDF password check and verify that a late success
    leaves the preview locked. Retry with `Unlock`.
  - Verify PDF password unlocking, link confirmation, pager locking, and
    restricted `Preview only` status kept inside `Details` without overlaying
    PDF pages; verify hosted website and presentation WebView isolation,
    user-activated external link handoff to Custom Tabs / mail apps, and
    shimmering vs. reduced-motion media skeletons.
    With no browser or mail app, check that the active preview reports the
    failed handoff without reloading the page.
  - Verify a certificate error alone ends presentation loading and a later
    authorized preview remains usable if the previous load reports more errors.
- On iOS:
  - Verify static `<= 16 MP` native scroll zoom vs. `> 16 MP`, animated, and SVG
    sandboxed zero-JS local web view, VoiceOver `Zoom in` / `Zoom out`, and
    full-screen `"Unable to open result"` / `"Retry"` replacement on error.
  - Verify native system media player autoplay for video vs. paused start for
    audio, native fullscreen/PiP/AirPlay/speed controls, and the audio-session
    conflict banner
    (`"Audio is unavailable right now. End any call or recording in another app, then try again."`).
  - Verify native Quick Look for PDF and `.pptx` files, and the isolated
    ephemeral web viewer for both hosted presentations and hosted websites
    (floating `"Loading page…"`, 1-time expired URL renewal,
    `Share website link` for hosted/published sites vs. file download/share for
    file/reference presentations, and `"Open in browser"` on hosted-site
    resolution failure).
