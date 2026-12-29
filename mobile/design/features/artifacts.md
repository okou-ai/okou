# Artifacts

This chapter covers discovery, access, preview controls and navigation. See
[Document viewers](document-viewers.md) for reading and inspecting files,
[Media viewers](media-viewers.md) for images, playback, PDFs and hosted
content, and [Sharing](sharing.md#artifact-sharing-export-and-access) for
links, roles, exporting and `Open with`.

## Artifact catalog

Open `Artifacts` in [Workspace search](workspace-search.md). Use `Search` and
open matching items in their native previews. On iOS, an empty query shows
`Search artifacts` and asks for a term. Open the web Artifacts page for
addresses the native sheet cannot read.

The Android directory supports browsing without a query. Use
[segmented rows](../shared/components.md#list-rows-and-segmented-lists) and a
[secondary filter](../shared/components.md#search-bars-and-filters) for `All`,
`Favorites`, `Files`, `Websites`, `Images` and `Presentations`.

- Group newest first by local generation day. Use `Today`, `Yesterday` or
  localized month and day, adding year when different. Show local time on each
  row. Begin with a day heading and four row placeholders. Append only a row
  when loading more.
- Use `file-text` for documents, `globe` for websites, `presentation` for
  presentations, `video` for video, `file-audio` for audio, `file-archive` for
  archives and `database` for SQLite. Keep file rows for photos, videos and
  PDFs returned as files, opening the matching viewer. Include audio in All,
  search and mixed sequences.
- Use [catalog refresh](../shared/state-and-feedback.md#catalog-memory-cache)
  for changes and reconnect. Update
  [conversation resources](conversation-tools.md#conversation-resources) for the open
  chat. Preserve search, filter, reading position and loaded items. Keep a
  failed page’s tail notice until that page changes or the list ends.

## Favorites and deletion

Open readable items on tap. Put a trailing `ellipsis-vertical`
[action menu](../shared/components.md#menus-panels-and-confirmation-dialogs) on
directory and chat resource rows. Append the same actions after link controls
in the remote preview. Include chat links only for a confirmed readable
artifact. Leave local attachments, extracted entries and external links out of
these actions.

### Favorites

Offer `Add to favorites` or `Remove from favorites` to readers once the state
is known. Add a `star` to the tile without moving text. Reflect changes across
views immediately and keep the preview open. Disable repeat actions while
saving. On failure restore the last confirmed choice with
`Couldn’t update favorites.` in the originating pane.

In `Filter artifacts`, `Favorites` replaces the type filter. Keep the keyword
and group newest first by local time added. Show `No favorites yet` for an
empty collection. Skip inaccessible items during paging. Where a saved
relation remains, show `Unavailable` without a name or image and offer only
removal.

### Delete

Show `Delete` last for confirmed owners only. Confirm `Delete artifact?` with
its name and `Cancel` / destructive `Delete`. Explain the effect for that type.

- Files leave Artifacts and sharing stops. Chat history and downloaded copies
  remain.
- A hosted website or presentation goes offline with all published versions.
- A shared chat link expires. The original chat remains.

Lock the dialog during `Deleting…`. On failure keep it open with
`Couldn’t delete artifact.` and allow retry. On success remove the entry across
directories, search and resources. Close matching previews. Keep saved
favorites unavailable until removed. Recheck permission when reopening the
original chat file.

## Preview framing and containers

Use the same recognition in search,
[result cards](conversation-cards.md#result-cards) and
[Deliverables](conversation-cards.md#deliverables). Recognize
canonical artifacts, uploaded files, media links, published sites and exact
official template links. Open listed illustrations as images and HTML embeds as
[hosted content](media-viewers.md#presentation-viewer). Treat unlisted
neighbors as ordinary links. Reject unsafe paths.

### Access and refresh

- Use confirmed permissions for each file. A temporary preview link grants no
  export or sharing rights. Keep public content separate from signed-in access.
- For restricted results show `Preview only` under `Access` in
  [Details](#details) or Image details where available. Keep the canvas
  unobstructed and omit original download, export and file sharing. Preserve
  permitted reading, zoom and text actions.
- Refresh active previews when the artifact or source changes and on reconnect.
  Keep usable content, including an open archive or database, through checks
  and temporary failures.
- On deletion or confirmed access loss immediately remove affected content,
  metadata and controls everywhere, including chat links, nested entries and
  search during typing. Clear a replaced file’s old preview. Preserve unrelated
  previews, Find and reading positions.

### Android

Use [window and pane rules](../shared/layout-and-navigation.md#window-and-pane-rules).
Open full-screen in one pane or in the detail pane with `maximize-2` /
`minimize-2` controls. Use
[page motion and predictive Back](../shared/motion.md#page-transitions-and-predictive-back)
on phones and update wide panes in place. Keep system bars visible. Use
[adaptive panels](../shared/components.md#menus-panels-and-confirmation-dialogs)
for confirmation flows and unpreviewable temporary local files.

- **Canvas** fills the stage below the `64` toolbar without padding for images,
  videos, video avatars, PDFs and hosted content.
- **Reading** centers text, tables, archives, database overviews, audio,
  slide-file summaries and unsupported files in a column up to `768` wide. Use
  `20` side insets on phones and `32` in wide panes, `16` above and `24` below.
  Omit a separate header.
- **Toolbar** starts with Back and the settled filename. Use a single line with
  middle truncation and a full accessible label. Until known, show `Artifacts`,
  `Search results` or `Chat resources`. Offer `Share file` / `Share image` or
  `Open in browser` for a web destination.
- **Overflow** lists eligible actions in order. Start with
  [Find](#find-and-filter-in-previews), `Copy content` or `Copy preview`, then
  [Details](#details), `Open in browser` if Share occupies the bar,
  `Open with`, `Save file` / `Save image`, `View source conversation` and link
  or access actions. Hide an empty menu. Back from the source returns to the
  same item.

### iOS

Use a native navigation sheet with inline filename and trailing `x`. Let
documents use the system page width on iPad. Place contextual controls directly
before Close.

- Offer `Copy content` for readable text and `Share or save to Files` for
  authorized files. If the original is needed, offer
  `Download file to share or save` with `Downloading file` progress.
- Use [hosted sharing actions](media-viewers.md#presentation-viewer) for sites
  and slides. Multi-image galleries add `Previous image` / `Next image`
  chevrons.
- If supplemental information fails, keep content open and show
  `File details unavailable` with `Some file details could not be loaded.` and
  `Refresh file details` at the bottom.

### Waiting and failure

Follow
[media placeholders](media-viewers.md#full-screen-media-skeletons)
and
[empty states](../shared/state-and-feedback.md#empty-and-failure-presentation).
Keep permitted export and source actions available. Overlay `Saving file…`,
`Preparing to share…`, `Preparing to open…` and messages without shifting
content.

- Android uses `Couldn’t load preview`,
  `No preview is available for this file`, `Source unavailable` or
  `You don’t have access to this artifact`. Offer `Try again` only for
  recoverable reads. Center
  [compact secondary actions](../shared/components.md#tool-directories-and-actions)
  below the message. Offer `Open with` when allowed, or `Open in browser` for
  web content. Local files and archive entries offer only the permitted
  handoff.
- iOS uses `Unable to open result` and `Retry` for load failures,
  `You do not have permission to view this result.` on refusal or
  `Preview unavailable` for unsupported files. Show
  `Share this file or save it to Files to open it in another app.` only with
  export rights.

## Details

On Android open a scrollable sheet with filename and
[read-only cards](../shared/components.md#read-only-detail-cards) for kind,
creation time, access and source conversation. Local files and archive entries
show kind and size. Hide the action during initial reading, after refusal and
for locked entries.

Put `Image details` (`info`) first on a settled image. Show known information
from the original on demand. Omit missing fields, empty sections and a lone
Basic information heading.

- **Basic information** includes oriented dimensions, pixel count, format,
  rounded and exact file size (extracted size for entries), type, color space,
  access and `Play count` including the first play or `Infinite`. A
  single-frame GIF is static. Reduced motion preserves the reported type. SVG
  shows `No fixed resolution`.
- **Capture information** includes recorded time and offset, camera, lens,
  aperture, shutter speed, ISO, focal length, 35 mm equivalent, exposure
  compensation, white balance and flash.
- **Location and other information** includes only embedded coordinates,
  altitude, software, artist and copyright. Never request device location or
  show owner identifiers or serial numbers.

Keep known values and access status when metadata is unreadable. If only a
thumbnail is available or the original cannot be identified, explain that
original details are unavailable. Never substitute thumbnail dimensions. Keep
the sheet open through upload of the same image. Close it on page change,
replacement or access loss. Dismiss back to the same zoom, position and menu
trigger.

## Continuous browsing

Keep the order seen at opening. Return to the opener on Back with reading
position and
[keyboard focus](../shared/components.md#press-hover-focus-and-selection).
Prioritize the settled page. Prepare neighboring covers without playing media
or downloading uncached PDFs or archives.

- Android mixes types in list, reply, message, draft or document order. Use the
  first occurrence of repeated artifact links. Support swipes, arrow keys and
  accessible previous/next actions. A zoomed image, PDF selection, scrubber or
  horizontally scrollable surface owns a drag it can handle. A fresh drag at a
  horizontal boundary can change pages.
- For a known total above one, show a noninteractive tabular `2 / 5` capsule
  `8` above the bottom inset, video controls or diff bar. Keep feedback above
  it. Omit it for reply galleries and announce position instead. At loaded
  boundaries, show a small
  [floating control](../shared/components.md#floating-controls) with progress
  or `Couldn’t load more`. Keep valid neighbors available.
- iOS uses native snap paging for reply images and uploaded images, with a
  count only for uploads. Disable paging while zoomed. Show the original on the
  settled page.

## Find and filter in previews

On Android offer `Find` for ready searchable text, Markdown, formatted JSON,
code, supported PDFs, archive listings and loaded table rows. Include remote
files, draft and mail attachments and nested entries. Exclude empty, locked,
failed and unsupported content, media, hosted pages, database overviews and
schema panels. For iOS ZIP search see [Archives](document-viewers.md#archives).

Replace the toolbar in place with
[search](../shared/components.md#search-bars-and-filters), `Close find`, a
politely announced `current / total` counter and `Previous match` / `Next match`
for navigation. Use `Find in preview`, `Filter files` or `Filter rows`. Update 150
ms after typing commits and immediately on Clear. Reserve the widest counter
including `1,000 / 1,000+`, `Searching…` or `2,000 / 2,000`. Wrap controls
below when the field would have less than `136` available.

- **Text** matches without case, highlights up to 1,000 results
  (`SecondaryContainer` / `OnSecondaryContainer` for non-active matches,
  `PrimaryAction` / `OnPrimaryAction` at `>= 4.5:1` for the active match), wraps
  navigation and reveals the active hit in both directions. Show `0 / 0` when
  empty. Preserve truncation notices. Follow visible Markdown reading order
  including table cells and code. Exclude hidden descriptions, diagrams,
  embeds, controls and Full Code overflow. Keep matches separate across media
  and formulas.
- **PDF** searches pages progressively, reveals the active hit and locks
  sequence paging. Preserve fixed multiply paper highlights (`#99FFEB3B`
  non-active and `#CCFF9800` active, `>= 11:1`) across themes.
- **Files and rows** filter without case and omit navigation arrows. Follow
  [archive](document-viewers.md#archives) and
  [table](document-viewers.md#tabular-data-previews) behavior.

Back dismisses the keyboard, selection, top menu or dialog, Find, wide
fullscreen, nested viewer and finally preview in that order. Closing Find
clears matches and restores focus. Changing pages resets Find. Preserve the
parent filter when opening an archive entry.

## Text-selection quoting into chat

Offer `Quote` after `Copy` in native text selection or append it to the Android
PDF menu. Include Markdown, plain text, logs, code, configuration, formatted
JSON, CSV/TSV and partial or raw text. Exclude headers, truncation notices and
blank selections.

Require a confirmed file and editable chat. Use the enclosing chat for chat,
Resources and their single linked-document layer. Use the authorized source
chat for catalog or search, excluding linked overlays there. Omit Quote for
extracted files, draft attachments, links without confirmed files, unavailable
previews, New Chat, For You, share mode and read-only drafts.

Append the exact selection and filename to the
[composer draft](composer.md#quoted-passages). Clear selection and focus the
new note. Return directly to the originating chat. From search or catalog open
the source chat and let Back restore the preview position for another passage.

## Verification

- Check search, day grouping, paging and updates without losing the current item.
- Check favorite recovery, owner deletion and immediate removal of inaccessible
  content.
- Verify readable restricted previews, metadata omissions and permitted actions.
- Check phone, wide and sheet layouts with long names, large type and reduced
  motion.
- Check paging, zoom, nested Back and keyboard return to the opener.
- Verify Find across text, PDFs and filters, including narrow reflow and both
  themes.
- Verify Quote eligibility, multiple passages and the return path to the
  document.
