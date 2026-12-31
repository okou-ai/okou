# Media viewers

Use
[preview access, actions and framing](artifacts.md#preview-framing-and-containers),
[continuous browsing](artifacts.md#continuous-browsing) and the
[media loading states](#full-screen-media-skeletons) below
across chat, search, resources and favorites. Keep signed media separate from
account credentials. See [Document viewers](document-viewers.md) for reading
and inspecting files.

## Full-screen media skeletons

On Android, the image, video, PDF, and presentation viewers shimmer with the
rest of the app: the active page's placeholder carries the shared shimmer
([Motion](../shared/motion.md#timing-curves-and-reduced-motion)), with no
visible text. With animations off, it also centers `Loading image…`,
`Loading video…`, `Loading PDF…`, or `Loading preview…` (`bodyMedium`
`OnSurface`, `8dp` padding, expanding up to `260dp` width if needed). Announce
the active label politely once at `250ms` on entry or pager settle. Adjacent
pager placeholders stay static and silent. On iOS, media viewers instead show a
quiet inline spinner with `Loading result…` (images, audio, PDFs, and files) or
`Loading page…` (hosted web previews), or a centered spinner over the video and
adjacent image-pager stages.

## Image viewer

Show any available thumbnail immediately and preserve the viewpoint as the
original arrives. Fit without cropping. Support pinch, pan, double-tap between
`1×` and `3×`, at least `4×` maximum zoom and accessible `Zoom in` /
`Zoom out`. Give the image pan priority while zoomed. Keep controls clear of
the image. [Image details](#image-details) below covers metadata and access.

### Android

Use a flat `Surface` stage with clipped zoom. Preserve zoom point through
rotation and pane changes. Provide `Fit image`, directional pan and adjacent
page actions to assistive technology. Arrow keys pan when zoomed and page at
fit.

Play supported animations on the active page, including while zoomed,
respecting their loop count. Omit a playback bar. Pause offscreen. Hold the
first frame on adjacent pages and under reduced motion.

Keep a usable thumbnail with a bottom `Couldn’t load image` pill on temporary
failure, or show the shared failure state if none exists. Offer `Try again` for
a failed [sent attachment](conversation-content.md#sent-attachments), including after
reopening. Confirmed expiry, deletion or revocation shows `Image unavailable`
and removes original-dependent actions. Keep Back and paging.

### iOS

Announce `Image. Pinch to zoom, or double tap.` Support large, animated and
vector originals without allowing scripts or external content. For both sent
images and generated results, reserve the toolbar position before Close for
`Downloading file` progress, even when a thumbnail is visible. Replace it with
`Share or save to Files` when the authorized original is ready. On a recoverable
failure offer `Retry download` in the same position. Keep the stage's
`Unable to open result` message and applicable `Retry` action. Omit export
actions for preview-only images. When the gallery opens or a retry succeeds,
the visible page and share action must both refer to the selected image.

### Image details

On Android, put `Image details` (`info`) first on a settled image. Show known
information from the original on demand, omitting missing fields, empty
sections, and a lone Basic information heading.

- **Basic information** includes oriented dimensions, pixel count, format,
  rounded and exact file size (extracted size for entries), type, color space,
  access, and `Play count` including the first play or `Infinite`. A
  single-frame GIF is static. Reduced motion preserves the reported type. SVG
  shows `No fixed resolution`.
- **Capture information** includes recorded time and offset, camera, lens,
  aperture, shutter speed, ISO, focal length, 35 mm equivalent, exposure
  compensation, white balance, and flash.
- **Location and other information** includes only embedded coordinates,
  altitude, software, artist, and copyright. Never request device location or
  show owner identifiers or serial numbers.

Keep known values and access status when metadata is unreadable. If only a
thumbnail is available or the original cannot be identified, explain that
original details are unavailable without substituting thumbnail dimensions. Keep
the sheet open through upload of the same image; close it on page change,
replacement, or access loss. Dismiss back to the same zoom, position, and menu
trigger.

## Video and audio playback

Show posters on video cards and tiles. Pause when leaving the viewer or
backgrounding the app.

### Android playback

A tapped inline or attachment video starts immediately. Catalog, search,
resource, result-card and adjacent videos open paused on their posters, as do
foreground returns. Wait for Play before loading remote video in those cases.
Preserve the `Avatar` label and `video` icon on video avatars.

Keep the poster under the
[play badge](../shared/foundations.md#color-exceptions) until the first frame.
Use a `16:9` placeholder without a poster. Keep the whole video visible above
the bar. Show `Video unavailable`, `Source unavailable` or
`Couldn’t load preview` as appropriate.

Use one playback bar for video and audio.

- **Play and pause** use `play` and `pause`. Replay from the beginning after
  completion. Ring the button with progress after 250 ms of buffering.
  Scrubbing stays with the slider.
- **Speed** offers `0.5x`, `0.75x`, `1x` (`Normal`), `1.25x`, `1.5x` and `2x`
  with a checked choice. Preserve pitch. Show the rate with tabular digits in
  `OnSurfaceVariant` at `1x` (matching the time readout instead of `Primary`),
  stepping to SemiBold `OnSurface` at other speeds.
- **Mute** switches `volume-2` / `volume-x` for this player only. Keep
  `volume-x` disabled and announce `No audio track` for silent media. Mute and
  speed are available before Play.
- **Layout** fits one row when the slider has at least `160` available.
  Otherwise put the full-width slider above controls. Move time below on narrow
  screens or at large sizes. Reserve the widest speed and hour-format elapsed
  and total times from the start. Leave time blank until known.

Keep one active player on the settled page. Disable bar input during a swipe.
Pause on audio focus loss, headphone disconnect or page change. Preserve each
item’s position, speed, mute and play or pause choice through recovery of the
same media. Keep per-item settings through paging and resize, resetting them
for a fresh visit.

### iOS playback

Use the system player with fullscreen, Picture in Picture, AirPlay, scrubbing
and native speed selection. Video opens with a centered spinner and starts on
entry. Audio starts paused. Playback can be heard in Silent Mode.

If a call or recording prevents playback, pause and show a retryable banner.

> Audio is unavailable right now. End any call or recording in another app, then try again.

Use `Unable to open result` and `Retry` for load or playback failures.

## PDF viewer

Use native multipage vertical scrolling, pinch and double-tap zoom, pan, text
selection and password entry. iOS uses Quick Look for both files and extracted
ZIP entries, including thumbnail scrubbing and link handling.

Android adds a fast-scroll scrubber,
[Find](artifacts.md#find-and-filter-in-previews) and
[Quote](artifacts.md#text-selection-quoting-into-chat). Keep forms and image
selection disabled. Suspend sequence swipes and arrow paging during zoom,
selection or a PDF dialog.

- Use a `3:4` placeholder. Keep the appropriate
  [failure actions](artifacts.md#waiting-and-failure) for `Couldn’t load PDF`,
  `Couldn’t open PDF`, `Source unavailable`, `PDF unavailable` or
  `You don’t have access to this artifact`.
- Use a masked password with visibility toggle. Show
  `Incorrect password. Try again.` inline. Allow cancellation even while
  checking. Leave the document locked with `lock` and `Unlock` after
  cancellation. Where unsupported show
  `Password-protected PDFs aren’t supported on this device`.
- Confirm supported web and email links with `Open link?` before
  [external handoff](../shared/layout-and-navigation.md#external-links).

## Hosted websites and presentations

From any entry, open the live website or HTML presentation in the full
viewport. Reserve covers for cards and lists. Isolate the page from signed-in
app content. Keep navigation within that site. Open user-activated external web
and email links in the
[browser or mail app](../shared/layout-and-navigation.md#external-links). A
failed handoff leaves the page visible with feedback.

Use a temporary authorized address for a restricted preview. Keep
[link sharing](sharing.md#artifact-sharing-export-and-access) on the current
public or owner address, including a confirmed custom domain. Never share
temporary access links.

- **Android** uses a `16:9` placeholder. `Open in browser` launches a Custom
  Tab. Preserve scroll during refresh and show temporary failure in a bottom
  pill. Keep vertical scrolling and pinch inside the page. Hand horizontal
  swipes to the pager at the edge. A certificate warning, including for
  embedded content, stops loading with `Couldn’t load preview`. Offer no bypass
  or automatic retry on return. A newly authorized visit can load again.
- **iOS** shows `Loading page…` in a floating capsule. Allow inline playback.
  Recover an expired preview once before offering inline `Retry`. If the site
  cannot be resolved also offer `Open in browser`. Use `Share website link` for
  hosted or published sites and file actions for file, reference or published
  HTML presentations.

### Presentation files

Open `.pptx` files as a summary in the Android reading frame or in Quick Look
on iOS. Keep authorized file actions available.

## Verification

- Check thumbnail replacement, zoom, large images, animation and reduced motion.
- Check video start behavior, audio interruptions, silent tracks and per-item
  settings.
- Check long durations, buffering and page counts with narrow widths and large
  text.
- Check password cancellation, unlocking, selection, links and paging in PDFs.
- Check restricted access, revocation and recovery without exposing private
  links.
- Verify live websites and slides, failed external handoff and file-backed
  presentations.
