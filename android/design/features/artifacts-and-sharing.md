# Artifacts, previews, and sharing

## Artifact catalog

Host the artifact catalog inside the `Artifacts` category of the unified
[workspace search](inbox.md#workspace-search) omnibox hub, using the shared
search field (labeled `Search artifacts` while on `Artifacts`) and
the [shared directory](../shared/components.md#tool-directory-and-actions)
rows. Expose type filtering from the trailing `filter_list` `WorkspaceMenu` on
the category strip in order: `All`, `Files`, `Websites`, `Images`, and
`Presentations`, highlighting the filter icon with `SecondaryContainer` /
`OnSecondaryContainer` whenever a type other than `All` is selected. Show
authorized artifacts in 16dp-inset segmented
[list rows](../shared/components.md#list-rows) grouped by local generation
day, most recent first, in both browse and name search. Show Today and
Yesterday, then localized month and day for other dates in the current year
and include the year for dates in other years. Omit weekdays and empty groups.
Rows show only the local clock time, following the device's hour cycle.
Headers use `titleSmall` (14/20sp, weight 500) supporting color aligned with
the 16dp card edge, with 8dp bottom padding before segmented cards, 8dp top
padding on the first heading, and 12dp above subsequent headings. Initial
loading placeholders use a 4-row segmented skeleton starting 8dp below the
filter strip. A trailing paging placeholder continues the last segmented
group `SegmentedGap` (2dp) below the last loaded card. Clearing search returns
to browse with the current type filter. Show available thumbnails or type
symbols in the same slot. Back restores query, type filter, position and
source focus.

`All` queries without a `kind` restriction; `Files`, `Websites`, `Images`, and
`Presentations` query `FILE`, `HOSTED_SITE`, `IMAGE`, and `PRESENTATION`
directory results respectively. `FILE`-kind photos, videos, and PDFs returned by `All`
or `Files` keep the file row type and icon, and open based on detail MIME type
using the image viewer, video preview, or [native PDF viewer](#pdf-viewer). Continue the same directory query with
server order. Audio stays reachable in `All`, search, and mixed message
sequences when it has a preview. Workspace artifact catalog queries use the
shared ten-minute
[catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache):
reuse a fresh same-query entry on hub, tab, or filter entry while refreshing,
preserve the active preview sequence's query while open and visible content
across foreground return, expire stale memory-only entries on reentry so
expired reads use shared first-read feedback, and keep disk-backed conversation
resource snapshots outside memory expiry. Use shared feedback for new reads and
paging.

## Artifact previews

Use the same preview and permission rules from catalog, search,
conversation resources and chat cards. Preserve its source on two-pane
open. Recognize both Markdown-linked and bare previewable artifact URLs across
canonical references (`/artifacts/<32-hex|10-alnum>[.<ext>]` with UUIDv1–v8
validation), authenticated Web uploads (`/api/web/file-url?file_id=…`), short
public artifact origins (`a.okou.io` and `files.sites.vm7.io`
`/<10-alnum|24-hex>.<ext>`), platform file CDNs (`cdn.okou.io`, `cdn.vm0.io`,
`cdn.vm7.io`) and normalized legacy `/f/<user>/<dir>/<file>` or
`/artifacts/<user>/<dir>/<file>` paths, hosted and published sites
(`*.okou.app`, `*.sites.vm0.io`, `*.sites.vm7.io`, distinguishing `pv-`/`ps-`/`sh-`
and `sites.vm0.io` published static sites from API-previewed hosted sites), and
the exact official template and welcome-thread preview URL allowlist (never a
static-host prefix). Resolve authenticated uploads through the existing file-URL
grant endpoint. If the link omits a filename extension, use the granted file's
name to select its viewer and preserve any supplied display name. Use
credential-free transfer for previewing and saving published files. Show a
cover and a browser action for published static HTML sites without embedding a
`WebView`. See
[sequence scope](#continuous-browsing) for full-screen rules.

Resolve canonical references identically on the trusted platform origins defined
in [conversation links](conversation.md#links-and-cards), preserving their file
identity and preview fragment. Keep authenticated Web uploads limited to relative
paths and the configured web/API origins. Canonical references must be query-free.
Do not promote paths containing parent-directory traversal into canonical
references, artifact previews, or upload grants. Signed external file URLs retain
their query and fragment for transfer.

### Preview container and viewport framing

Choose preview containers and viewport framing by task and media shape:

| Layer | Rule |
| ----- | ---- |
| Container | Content-consuming previews open in a full-screen route on phone (`< 840dp`) and in the detail pane on wide windows (`>= 840dp`). Action-confirmation flows (such as [Mail draft review](conversation.md#mail-draft-review) and [Share conversation](conversation.md#share-conversation) preview) and unpreviewable ephemeral local files remain in the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs). |
| Spatial and canvas media | Images, videos, video avatars, PDFs, and hosted HTML presentations use `ImageViewerSurface` and the 64dp `ImageViewerToolbar` with **0dp stage padding** below the bar. |
| Linear reading content | Markdown, plain text, code, and structured text center a reading column up to `768dp` with `20dp` horizontal inset on phone and `32dp` in wide detail. |
| Light media and summaries | Audio playback, published website covers, `.pptx` file presentations, and unsupported file fallbacks use the centered full-screen / detail-pane layout with structured metadata and shared controls. |
| System bars | Keep status and navigation bars visible with `WindowInsets.safeDrawing` and the 64dp toolbar; do not hide system bars in an immersive mode. |
| Wide layout (`>= 840dp`) | Keep the detail pane beside the list with `fullscreen` / `fullscreen_exit` expand and collapse. |

| Area                    | Specification                                                                                                                                                                                                                                                                                                                                                                                                     |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat card               | Use the [conversation resource card](conversation.md#conversation-resource-cards) with the artifact name and type. Use the thumbnail slot for images and video, with the type icon as the fallback. Leave 12dp from preceding text and 8dp between cards.                                                                                                                                                         |
| Reading and summary frame | Applies to documents, audio, website covers, `.pptx`, and unsupported files. Center up to 768dp. Use 20dp horizontal inset in full screen, 32dp in wide detail, 16dp top and 24dp bottom, plus safe insets. Use the 64dp `ImageViewerToolbar`, Back target 48dp, horizontal inset 12dp one pane or 28dp wide, and the centered `labelLarge` browsing scope label below. |
| Item title and metadata   | 20dp type icon, 8dp gap, one-line `titleLarge` (22/28sp) in `OnSurface`. Expose full title when ellipsized. Type, available creation time, and `Preview only` are supporting `bodyMedium` (14/20sp) 4dp below.                                                                                                                                                                                                    |
| Source chat               | Show the accessible known title in a start-aligned [inline text action](conversation.md#inline-text-actions) in metadata. Include a 16dp supporting `arrow_forward` 8dp from label, and announce `View source conversation` and full chat title. Return from the chat to the same item, scroll and focus.                                                                                                         |
| Actions                   | Keep image, video/avatar, PDF, and hosted HTML presentation actions in the viewer app bar (`more_vert`). Files, audio, site links and access management use the common `DropdownMenu` from `more_vert` (exposing `Open with`, `Share file`/`Share image`, and `Save file`/`Save image` whenever original export is authorized and not a blocked Android package installer). Websites use `OutlinedButton` for `Open in browser` 12dp from metadata or source; unsupported/unpreviewable file fallbacks show a centered Material 3 `OutlinedButton` (`Open with`, `open_in_new`, `>= 48dp`) below the status copy when external open is permitted. |
| Content                   | Preview starts 12dp after heading and actions and fills the column. Document uses the page surface and `bodyLarge` (16/24sp) text, with `titleLarge` (22sp) bold H1 and bold H2–H6 headings. Audio uses the shared Material 3 playback bar in the column. Hosted HTML presentations open in the full-viewport [presentation viewer](#presentation-viewer) while `.pptx` file presentations use the file fallback card; videos and video avatars open in the full-screen [video viewer](#video-and-audio-playback); PDFs open in the full-screen [PDF viewer](#pdf-viewer). |
| Waiting and failure     | Hold the type's geometry and use the shared wait threshold. In the same region center wrapping 14/20sp supporting `Couldn’t load preview`, `No preview is available for this file` or `Source unavailable` as applicable. Preserve readable cached content. Keep authorized Save, Share, Open with, and source actions. Overlay in-progress `Saving…` / `Preparing to share…` / `Preparing to open…` feedback and export/copy Snackbars at the bottom without shifting reading content. |

Website detail uses only a static server cover at full content width
and original aspect ratio. If missing or failed, show type icon, title,
source and permitted actions directly. The
[external link rule](../shared/layout-and-navigation.md#external-links)
defines `Open in browser` as a system-browser handoff. Report launch failure
in the preview's Snackbar. Returning preserves preview state and action focus.
Use shared loading, failure and cache access rules for other types.
Back from preview returns to its original catalog, search or message.

Opening a document, video, or PDF preview from a conversation or Resources and
following a preview's source conversation use
[horizontal slide-over page motion](../shared/components.md#motion).
Back restores the source. Image routes use the treatment below.

## Continuous browsing

Start at the clicked item and lock source, query, filters and order.
Include the already loaded confirmed entries with preview, allowing
limited previews when metadata and system actions are available.
Newly generated results join on reentry. Keep the sequence stable
through background refresh.

| Source                                      | Sequence                                                                                                                                                                                        |
| ------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace artifacts                         | Current loaded authorized results in directory order. All and Files can mix documents and file-kind photos, videos, or PDFs. Images includes only the directory's Image kind. Continue the same query. |
| Conversation resources and workspace search | Current artifact results, preserving order. Search stays within that result set.                                                                                                                |
| Okou reply                                  | Inline media, previewable artifact links (including table cells) and cards in reading order, followed by the displayed cards from earlier progress messages.                              |
| User message                                | Same attached previewable media and files in reading order, with the same sequence before and after acceptance.                                                                                 |
| Draft and Markdown reader                   | Use readable draft image addition order, or clickable images within one document.                                                                                                               |

Opening any of these reply items starts at its page. Use the reply on
screen at the time of the tap, even if the next update turns a paragraph
into a table or a new reply moves the card below it. A later tap uses
the updated reply. Repeated links and cards for the same artifact share
its first position. Use the label of the tapped occurrence for the preview
description. Preserve intentional repeated inline media tiles in reading
order with their own descriptions.
Back returns to the control that opened the preview. If a new reply in
the same turn moved the card below the reply, focus it there without
expanding the earlier messages. Match the same file even when the earlier
card links to a different position in it. If the card disappeared, focus
the reply.
For a text link, reveal its message and focus the same link even if a
card moved out of the paragraph or the time format changed while the
preview was open.
Expanded earlier messages each have their own sequence. Ordinary links
and images with active outer links keep their link navigation.

Use the viewer's 64dp small app bar with Back and appropriate end
actions. Center the browsing scope in the bar, even for one item. Keep
it stable while loading and paging. Use `Artifacts` or the active category,
`Search results`, or `Chat resources` for their respective lists. Use
`Reply content` for an Okou reply (including single thread-scoped artifact links), `Message attachments` for a user message,
`Unsent images` for draft images, `Attachments` for single draft or mail
attachments (including restored server-side chat-attachment links), `Artifacts` for standalone or document-linked single artifacts, and `Document media` for inline images and videos opened from a
Markdown document. A standalone named diagram uses its name. Use `OnSurface`
`labelLarge` (14/20sp, 500), one line, full accessible label. Keep item type and name in
non-image body header. Omit page and total counters. Change item
description, state, and permitted actions after the new page settles.
Use full screen on phone. Wide chat, draft, resources, and the omnibox hub
(`Artifacts` tab and `All` search hits) use the detail pane alongside the start
pane. A pane preview supports expand to full window and collapse back, keeping
the source list in place.

Use Compose `HorizontalPager` and an independently scrollable preview.
Drag within the content while showing the adjacent page continuously.
Let zoomed images, zoomed or selecting PDFs, horizontally scrollable content
(tables, code cards, wide display math, CSV/TSV, JSON, and hosted HTML
presentations), and player progress handle their own gestures. For horizontally
scrollable previews and blocks, a gesture that starts while content can scroll
in the drag direction stays owned by that scroll container across its limits;
a fresh horizontal swipe started at either scroll boundary (or when content
does not overflow) hands off to `HorizontalPager`. After returning a zoomed
image or PDF to fit, the next independent drag can turn a page. Keep vertical
scroll with its reader.
Use accessible previous and next actions where available and arrow
keys from the pager region. Focused editing or horizontal content
retains its own keys.

### Markdown documents

Open Markdown files from the catalog, conversation resources, search,
message cards, and local draft or mail attachments in the same selectable
reader. Use the conversation renderer for headings, lists, quotes, rules,
inline HTML, math and native tables. Keep document links inline. Never turn
them into message cards or approval controls. Open web links in Custom Tabs
and `mailto:` links in the mail app with a Snackbar on failure, and expose
code/table Copy actions with Snackbar feedback. Keep authorized chat and
artifact destinations in the app for synced workspace documents; local
attachment previews render full code inline without opening a separate
code or media overlay.

Use the conversation code card with highlighting, Copy and a 12-line
preview. Full Code replaces the document in its current pane, with the
same expand and collapse controls on wide screens. Overflowing tables, code
cards, and wide display math use per-gesture horizontal boundary handoff:
a gesture that starts scrolling horizontally keeps ownership across either
limit so dragging or flinging to an edge never accidentally turns a page,
while a fresh horizontal swipe started at either limit hands off to
`HorizontalPager`. Swiping elsewhere in the document always changes pages.
Mermaid diagrams toggle source and open the
zoomable diagram viewer on tap. Preserve each diagram's source visibility
on return and reuse cached diagram bitmaps on the first layout so the
content below stays in place.

Keep each document's reading position when paging away and back, even at
the end of a long file. Preserve expanded diagrams and the reading position
when a document leaves the neighboring pages and loads again. Show local
times on the first layout so they do not move the opener after Back.

When `markdownHtmlPreview` is enabled for the workspace, render closed
`html-preview` fences in workspace Markdown reports (catalog, search, chat
resources, inline message previews and linked document overlays) using the
conversation static HTML preview engine, resolving authorized managed images
under the document's inline image scope. Defer WebView startup, image loading
and mounting until a block is visible on the active resumed page and neither
vertical scrolling nor horizontal paging is in progress, while keeping matching
placeholder or cached height geometry on passive neighbor pages and Back
underlays. Retain measured heights across overlay returns, pager eviction and
document revisits at the same revision, width, scale and theme ink. Keep
unclosed fences, ordinary `html` blocks, local draft and mail attachment
previews, disabled previews and unavailable or failed previews readable as
standard code cards, falling back immediately when the switch turns off.

Browse inline images and videos together in document order, excluding
media with an active outer link. Full Code, Mermaid diagrams, inline media
galleries and linked artifacts open in a single terminal overlay level without
nesting deeper or leaving for another conversation from inside the overlay;
following another artifact link inside that overlay replaces the overlay in
place rather than stacking deeper, while long code renders inline in full.
(ZIP archive previews follow their own recursive entry stack described in
[ZIP archives](#zip-archives) below.) Back
from a reader, viewer or linked destination restores the opening document page,
scroll position and keyboard focus at the opener. When a paragraph or table
cell contains several links, focus returns to the exact link that opened the
destination. If a linked chat, message or run is unavailable, return to the
opening document, restore focus at the opener and report the failure in its
Snackbar. If the opening document changes or becomes unavailable, close the
overlay and show the updated state.

### CSV, TSV, JSON, code, and configuration documents

Open CSV (`text/csv`, `text/comma-separated-values`, `.csv`), TSV
(`text/tab-separated-values`, `.tsv`), JSON (`application/json`, `text/json`,
`.json`), and common source code and configuration documents (XML, YAML/YML,
TOML, INI/CFG/CONF/Properties/Env, CSS/SCSS, JS/MJS/CJS/JSX, TS/TSX,
Kotlin/KTS/Gradle, Java, Python, Ruby, Rust, Go, C/H/C++/HPP/CC/CXX, C#,
Swift, Shell/Bash/Zsh, SQL, Diff/Patch, `Dockerfile`, `Makefile`, plus
extensionless plain-text `README`/`LICENSE`/`CHANGELOG`/`AUTHORS`) up to
256 KiB from the catalog, workspace search, chat resources, message cards,
linked document overlays, local draft or mail attachments, and recursive ZIP
archive entries in the shared centered reading frame. Explicit specific MIME
types select the format first; generic `text/plain`, `application/octet-stream`,
or empty MIME types fall back to the filename extension or recognized
extensionless basename. Reject text payloads containing NUL bytes (`0x00`) as
unsupported across remote, local, and ZIP document reads. Keep standalone
`.html`/`.htm` (`text/html`) excluded from standalone document preview so
hosted/static HTML files keep their separate boundary, while highlighting
`.html`/`.htm` source when already extracted as text inside a ZIP archive or
served as `text/plain`.

- **CSV and TSV tables**: Parse strict RFC 4180 delimited records off the main
  thread (supporting UTF-8 BOM, `\r\n`/`\n`/`\r`, quoted fields, escaped `""`,
  embedded delimiters and newlines, empty cells, single-row header files, and
  trailing EOF blank lines) within bounded limits (up to 500 rows, 64 columns,
  and 4,000 cells, uniform column width). Render natively in Material 3 with
  12dp corners, 1dp `OutlineVariant` border, a fixed non-selectable card header
  showing `CSV` or `TSV` and `Copy table` (copying tab-separated rows with
  standard clipboard feedback), content-aware 64dp–240dp column widths, a
  `SurfaceContainerHigh` SemiBold header row, alternating `SurfaceContainerLow`
  rows, dividers, text selection, and per-gesture horizontal boundary handoff
  inside `HorizontalPager` (an inward drag or fling owns the entire gesture
  across both edges, while a fresh swipe started at either horizontal limit
  hands off to the pager). Fall back to raw selectable text when empty,
  malformed, ragged, or over budget.
- **Formatted JSON**: Iteratively validate and 2-space pretty-print RFC 8259
  JSON off the main thread (objects, arrays, and root primitives, preserving key
  order, duplicate keys, and exact numeric/string tokens, keeping empty `{}` and
  `[]` compact, bounded to nesting depth 64, 512 KiB formatted output, and
  10,000 lines). Render in a Material 3 `SurfaceContainerLow` code card with
  12dp corners, 1dp `OutlineVariant` border, a fixed non-selectable card header
  showing `JSON` and `Copy code` (copying formatted JSON with standard clipboard
  feedback), LTR monospace text without wrapping, `>= 4.5:1` contrast syntax
  highlighting distinguishing object keys, string values, signed/exponent
  numbers, and `true`/`false`/`null` literals across light and dark palettes,
  text selection, and per-gesture horizontal boundary handoff inside
  `HorizontalPager`. Fall back to raw selectable text when invalid or over
  budget.
- **Code and configuration files**: Prepare BOM-stripped UTF-8 source off the
  main thread within bounded limits (up to 10,000 lines and 512 KiB expanded
  display characters), normalizing line endings and expanding tabs to 4-space
  stops for monospace display while preserving original source text for
  clipboard copy. Render in the shared Material 3 `SurfaceContainerLow` code
  card with a fixed non-selectable header showing the resolved language/format
  label and `Copy code` (copying original source with standard clipboard
  feedback), LTR monospace text without wrapping, off-main `>= 4.5:1` contrast
  syntax highlighting across all eight palettes in light and dark themes (keyed
  on language, theme colors, surface background, and display text to prevent
  stale flashes on in-place or theme updates), text selection, and per-gesture horizontal boundary handoff inside
  `HorizontalPager`. Fall back to raw selectable text when blank or over budget.

### ZIP archives

Open ZIP archives (`application/zip`, `application/x-zip-compressed`,
`application/x-zip`, and `.zip` files with generic `application/octet-stream`
or empty MIME type) purely on Android from the catalog, workspace search, chat
resources, message cards, linked document overlays, and local draft or mail
attachments without server-side extraction.

- **Size cap, caching, and safety**: Enforce a 32 MiB archive ceiling both
  before remote download when file size metadata is available and during
  streaming transfer. Remote ZIPs share a dedicated application-owned 128 MiB
  Coil `DiskCache` LRU under `cacheDir/zip_cache` (separate from image, PDF,
  and media caches) with pinned open snapshots, working files under
  `cacheDir/zip_reads`, and corrupt-cache eviction. Adjacent ZIP pages in an
  outer `HorizontalPager` use cache-only lookups (`cachedOnly = true`) so
  swiping past an archive does not trigger unsolicited remote downloads. Decode
  legacy non-UTF-8 entry names with strict UTF-8 first and `GB18030` fallback
  when General Purpose Bit Flag bit 11 is unset; reject ZipSlip path traversal,
  absolute paths, drive letters, and control characters; filter macOS metadata
  (`__MACOSX/`, `.DS_Store`); detect encrypted entries (GPBF bit 0 or AES
  method 99) without failing the listing; and cap entry count (2,000), per-entry
  extracted size (256 KiB text, 16 MiB image, 32 MiB nested ZIP, 64 MiB
  PDF/audio/video/export), and compression ratio (> 100x above 1 MiB) during
  streaming extraction to synthetic per-layer filenames.
- **Directory-grouped flat layout**: Render ZIP archives inside the shared
  768dp `ArtifactReadingPreviewFrame` with the standard header (`folder_zip`
  icon, filename title, type/timestamp/`Preview only` metadata, and authorized
  source chat action) plus a single-line `bodyMedium` `OnSurfaceVariant`
  summary (entry count, total uncompressed size, and encrypted count when
  present; no tinted status chips). Display root-level files first in a
  Material 3 `SegmentedListItem` rounded card group without a directory
  heading, followed by subdirectories sorted alphabetically, each with a folder
  heading (`folder` icon + relative path, `semantics { heading() }`) and a
  `SegmentedListItem` group of alphabetically sorted files. Root-only archives
  omit directory headings. Show the shared 250ms delayed loading skeleton while
  cold-loading; show clear status states for oversized (`> 32 MiB`), empty, and
  corrupt archives (preserving Save/Share original when permitted) and an
  inline notice when all entries are encrypted while keeping every row
  inspectable.
- **Recursive entry preview sequence**: Every listed entry—including
  unsupported binaries, encrypted entries, and nested `.zip` archives—is
  clickable and participates in a nested `HorizontalPager` + `ImageViewerGroup`
  + `ImageViewerToolbar` sequence in exact flattened group order. Reuse the
  standard viewers (`ImageViewerPage`, `PdfViewerPage`, `VideoViewerPage`,
  `AudioMediaPreview`, `ArtifactReadingPreviewFrame` + `ArtifactTextPreviewBody`
  with per-gesture horizontal boundary handoff, and `PreviewStatus`) with
  `scopeTitle` set to the current archive filename and full wide-pane
  expand/collapse parity. Entry-level `more_vert` offers only `Open with`
  (except blocked Android package installer payloads), `Share file`, and
  `Save file`, gated by `!previewOnly` and non-encrypted status, never exposing
  parent link or source actions; unsupported and oversized exportable entries
  also render the centered `OutlinedButton` `Open with` CTA below the status
  copy (never on encrypted or unsafe entries). Nested `.zip` entries render their own
  directory-grouped flat list inline when settled and push unbounded additional
  sequence layers onto a lightweight stack without an artificial depth cap.
  Only the active settled entry is extracted on demand into its layer's
  isolated temporary directory; superseded entry files are deleted on swipe
  away (while retaining an active nested `.zip` beneath stacked child layers),
  and popping a layer, switching the root preview, closing the viewer, or
  revoking access immediately dismisses all recursive layers and deletes all
  extracted temporary files. Returning via Back restores scroll position and
  keyboard focus to the settled entry the user left on.

### Loading neighboring results

Prioritize the current item. Prepare the immediately adjacent items'
first-screen preview and metadata. Use ready art or thumbnail in the
moving page and the type's stable loading frame otherwise. Adjacent
audio/video stays paused. Upgrade original image after settling and
reuse ongoing reads. Use the [shared image cache](#shared-image-cache).
When returning to an image, immediately show its best authorized cached
preview. A thumbnail read fills an empty image preview. Reuse a
disk-cached original for the same confirmed file version, including on
adjacent pages without downloading. If the original has been evicted
from disk, keep the available preview visible while reading it again.

Prefer the dedicated thumbnail when available. A thumbnail link that
points to the artifact itself reuses the authorized original in the list
and viewer. A separate thumbnail follows its own file version and
access. If it becomes unavailable, the user can still open the
authorized original. After a temporary thumbnail failure, keep the last
confirmed image while its original version still matches.

A confirmed replacement drops the replaced preview and loads the new
version. Terminal failure or single-item access loss removes restricted
content and actions while retaining the page, Back and page navigation.
Full scope revocation leaves the restricted range. When an inline image
lookup confirms access again, chat and document galleries include that
source at every display size. Save reading and playback position on
departure. A different image starts at fit. Cancel work outside the
current or adjacent range.

At a loaded boundary, request a page once per direction when available.
Use that direction's existing pagination position. Android loads
later directory pages and uses already acquired results for earlier
continuation. Keep a natural boundary when group is fixed or
exhausted. A small circular edge loader (`SurfaceContainerHigh` pill without visible loading copy, carrying polite accessible status) preserves current position and zoom and stays inside the viewport above the video control bar so it never overlaps playback controls.
Append or prepend deduplicated results with the current item, toolbar,
focus and action stable. Merge after an active gesture settles and keep
an already exposed neighbor visible. Use local page-failure feedback
(`Couldn’t load more`) and the ordinary loading trigger on recovery.

Bind save, sharing, browser and source operations to their initiating
item. Closing a system picker or returning from a source restores that
item and focus. Closing the whole viewer returns to the first clicked
thumbnail, row or card even after paging. Fall back to the owning
reply or the nearest remaining row if the entry disappeared.
If the catalog has no surviving row, restore keyboard focus to the Artifacts category in the hub.

## Shared image cache

Catalog rows, website covers, chat and document images, connector icons
and the image viewer share the application-level Coil image loader,
using Coil's default memory cache and a 256 MiB raw-byte disk LRU under
Android's disposable app cache. Cached bytes survive app restarts,
sign-out and workspace changes. Stable file and delivery identities
ignore rotating URL signatures while distinguishing content revisions
and thumbnail transforms. Foreground reauthorization for the same
version reuses retained memory and disk entries. Completed chat image
uploads (within the image byte limit) and extracted video poster frames
are also retained under immutable file-ID keys so sent message bubbles
and viewers reuse them seamlessly across local-to-remote handoff without
redundant downloads while still honoring server authorization and
revocation. Pre-authorization previews are limited to uploads completed
within the current session and cleared on revocation, chat
unavailability, or workspace denial; fresh sessions wait for server
authorization before reading retained upload bytes from the shared disk
cache.

Keep an actively read or viewed original file readable through an open
disk cache snapshot for fitted decoding and zoom subsampling tiles. If
disk-cache retention is unavailable, keep serving active readers from a
temporary working file under disposable app cache until they release it.
Reuse a same-size thumbnail still in memory after its disk entry is
evicted, and reuse a viewport-size fitted decode from memory. Discard
unreadable or corrupt cached entries from disk and memory so subsequent
reads can recover.

A replacement selects a new immutable cache key. Permission denial or
revocation retires visible images, previews, metadata and actions without
erasing local media caches; see
[data patterns](../shared/state-and-feedback.md#data-patterns). Startup
discards legacy image cache directories with no migration or
compatibility read.

## Image viewer

Original images and thumbnails use the
[shared image cache](#shared-image-cache). The viewer retains file-backed
subsampling, progressive thumbnail upgrade and viewpoint restoration.

### Frame and app bar

Use `Surface` through system bars and in the safe viewport. The small
app bar has a 64dp baseline, 12dp side insets and 4dp action gaps.
Use `arrow_back` in `OnSurface`. End actions in order are
`fullscreen` or `fullscreen_exit` and `more_vert` for image actions.
Use `OnSurfaceVariant`
and standard `IconButton` with 24dp glyph, 40dp circular state layer,
and 48 × 48dp target. Reserve end slots in a sequence, keeping the
scope label stable if an action loses eligibility.

Use **0dp fit padding** on phone, in the wide pane, and expanded
full-screen. Every page has the same safe viewport below its bar.
Center the full original aspect ratio, fitting the nearest width or
height boundary. Use `Surface` background between pages, 0dp image
radius and elevation, and clip zoomed media at viewport edges.

### Loading and availability

| State                         | With accessible thumbnail                                                                                                                                               | Without thumbnail                                                                                                                                                                      |
| ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Waiting                       | Show it immediately, keeping actions permitted by current access.                                                                                                       | Start blank. At 250ms show a centered skeleton. Announce `Loading image…` once and display it with animations off.                                                                     |
| Original ready                | Upgrade in the same viewport, preserving zoom and the same image detail at the same screen position where possible. Respect orientation and clamp to actual boundaries. | Replace the skeleton with the fitted original.                                                                                                                                         |
| Temporary error               | Use bounded safe retry while retaining the thumbnail.                                                                                                                   | Keep the same skeleton during retry.                                                                                                                                                   |
| Terminal failure              | Retain thumbnail and overlay `Couldn’t load image` at the viewport bottom.                                                                                              | Use the shared failure illustration with `Couldn’t load image` in the same viewport.                                                                                                   |
| Original or image unavailable | For confirmed expiry, missing original, or revocation use the shared illustration with `Image unavailable`, removing original-dependent controls while retaining Back and valid paging. | For confirmed expiry, missing original, or revocation use the shared illustration with `Image unavailable`, retaining Back and valid paging. |

The skeleton uses `SurfaceContainerHigh`, 8dp corners, max width 260dp,
and known aspect ratio or 4:3. Reduce proportionally for a smaller
viewport. Keep the same size in light and dark themes. For motion,
label sizing and paging, follow the
[full-screen media skeleton exception](../shared/state-and-feedback.md#full-screen-media-skeletons).
Remove the skeleton as soon as the image arrives or loading terminates.

The thumbnail status is horizontally centered, 16dp from the bottom and
at least 16dp from sides, with `SurfaceContainerHigh`, 4dp corners, 8dp
vertical and 12dp horizontal padding. Use wrapping `bodyMedium`
`OnSurface`. Status and visuals share the original image viewport.
Scope original reads, retries and results to the item. On departure
stop its retry, reuse authorized work within the adjacent range, and
cancel when it leaves that range or closes. Reentry reads according to
current permission and cache.

### Gesture and component behavior

Use the [200ms image transition](../shared/components.md#in-place-motion)
for known image openings and ordinary closes from phone Search, from a
conversation or its Resources, from a workspace draft attachment, and from a
document. Base it on the opening item for the visit. Image loading and paging
keep their existing behavior. Workspace draft attachment previews open in the
shared full-screen / detail-pane preview route with predictive back, keeping
the wide chat list interactive; previews opened from modal sheets (such as
[reply forks](composer.md#reply-forks) and
[Mail draft review](conversation.md#mail-draft-review)) open full-window over
the sheet without an expand toggle.
Wide detail previews expand and collapse in-place across the workspace window
without the 200ms phone transition or viewer subtree recreation. Wide Search
detail selection remains immediate.

Use ZoomImage with Coil 3 as the current native integration and
`HorizontalPager` for sequence gestures. Use the image library for
double-tap zoom and fit, continuous pinch and pan, inertial decay and
edge handling. Touch interrupts motion from the currently visible
position. When zoomed, the image owns the pan including at its edge.
Pager owns fit-state single-finger swipe, default fling and snap.
Neighboring pages move and clip together during drag, including
reversal and cancellation. Update accessible image and actions at settle.

From initial fit, preserve zoom and image point through expand, collapse,
rotation and system panel return, constrained to the new viewport.
The view session owns item and image point. Source provides item
identity, order, description, authorized thumbnail and original, and
return position. Fit and original decode belong to the single-image
component. Save and Share belong to the item. Maintain
these behaviors if the library changes. Verify long and large images,
EXIF orientation, region decode and peak memory on a device.

Use TalkBack custom actions Zoom In, Zoom Out, Reset to Fit, available
pan directions, and available adjacent pages. Keep focus on the
current image and announce changed zoom or fit and new item status.
Show only actions allowed by current zoom and bounds. At fit, keyboard
arrows change page, and at zoom they pan. At reduced motion preserve
tracking and immediate scale, pan and focus while dropping extra
transition and release inertia.

## Video and audio playback

Video and audio playback share Jetpack Media3 (`ExoPlayer` + Material 3 Compose
controls) and an application-owned persistent `SimpleCache` (512 MiB LRU,
2 MiB byte-range fragments) under Android's disposable `cacheDir/media_cache`.
Remote media requests use a credential-free streaming HTTP client (no platform
`Authorization`, `Cookie`, or `X-Client-*` headers) and deterministic content
cache keys derived from immutable file/delivery identity so cached ranges
survive app restarts and presigned URL rotations without recreating a healthy
active player. Sent video and audio attachments with a readable local file play
directly from local storage without entering `SimpleCache` or fetching remote
bytes. If an uncached byte-range request returns HTTP 401 or 403 because a
presigned URL expired, renew the grant once and resume at the current playback
position with the same cache key; confirmed revocation retires the visible
preview without erasing local disk bytes.

### Full-screen video viewer and shared controls

Videos and file-backed video avatar artifacts (`Avatar`) open in the shared
full-screen media viewer (`ImageViewerSurface` and 64dp `ImageViewerToolbar`,
with wide-pane expand/collapse and overflow actions for Share, Save, Source
conversation, and link management). Avatar rows retain their `Avatar` type
label and `videocam` icon in catalog and resource lists while forwarding their
thumbnail poster and `updatedAt` cache identity into the video viewer. Fit the
video at original aspect ratio with 0dp stage padding inside the viewport above a
reserved bottom Material 3 control bar so both portrait and landscape frames
remain completely visible without control overlap. Use `ContentFrame` with a
`TextureView` surface (preventing pager and dialog clipping artifacts) and keep
the poster or placeholder shutter visible until the first video frame renders.

On a cold read without a playable source, show the 16:9 metadata skeleton at
250ms, with space reserved for the playback control bar. It shares the
[full-screen media skeleton exception](../shared/state-and-feedback.md#full-screen-media-skeletons)
with the image viewer. With animations off, show `Loading video…` inside
the active skeleton. Remove it when a source becomes playable or loading fails.
Use `Video unavailable` when a local or remote video is unavailable, `Source unavailable`
for a missing source, and `Couldn’t load preview` for transient read or playback failures.

The play badge over a video poster or its placeholder uses the
[video badge color exception](../shared/components.md#color-exceptions) in
the viewer, on inline video tiles, and on sent video attachment tiles.

Video and audio share the same Material 3 playback control bar: `PlayPauseButton`
(with Material Symbols `play_arrow` / `pause` and automatic replay from start
after completion), `ProgressSlider` (scrubbing and seeking without triggering
horizontal pager swipes), and tabular-numeral elapsed/total time
(`PositionAndDurationText`). Tapping Play on an inline conversation/Markdown
video tile or sent video attachment tile starts playback immediately for that
initially opened item; opening from the artifact catalog, workspace search,
conversation resources, or a Markdown link card—as well as swiping to an
adjacent video or returning to the foreground—opens paused on the poster
without downloading remote video bytes until Play is pressed.

Audio and video handle Android `AudioFocus` automatically, pause on headphone
disconnect (`ACTION_AUDIO_BECOMING_NOISY`), page swipe in `HorizontalPager`,
and `ON_PAUSE`, bound active viewer decoding to a single `ExoPlayer` instance
owned by the active settled page, and preserve playback position within the
visit. During audio or video preparation or mid-playback rebuffering past 250ms,
keep the playback control bar mounted and ring the Play/Pause control with a
circular progress indicator (static arc at reduced motion and polite live-region
loading label) instead of swapping the bar out, preserving focus, slider
geometry, and pause control.

## PDF viewer

PDF files across workspace artifacts, search results, conversation resources,
chat artifact links, sent chat PDF attachments, and staged composer draft PDFs
open natively via Jetpack PDF (`androidx.pdf:pdf-compose` +
`androidx.pdf:pdf-document-service`) inside the shared full-screen
`ImageViewerSurface` and 64dp `ImageViewerToolbar` (with wide-pane
expand/collapse and overflow actions for Share, Save, Source conversation, and
link management). Basic reading supports vertical multi-page scrolling,
pinch-to-zoom, double-tap zoom, pan, text selection, fast-scroll page
scrubber, and password-protected PDF unlocking. Keep form filling and image
selection disabled in Phase 1.

- **Cache and lifecycle**: Remote PDFs share an application-owned persistent
  128 MiB raw-byte Coil `DiskCache` LRU under Android's disposable
  `cacheDir/pdf_cache` (separate from the 256 MiB image cache) with a 128 MiB
  per-file ceiling, credential-free signed transfer, immutable file/delivery
  cache keys that ignore rotating URL signatures while distinguishing revisions,
  deduplicated in-flight fetches, active open-snapshot pinning (with a temporary
  working-file fallback under `cacheDir/pdf_reads` when disk retention is
  unavailable), and corrupt-file discard. Cached bytes survive app restarts,
  sign-out, and workspace changes; permission denial, revocation, or chat loss
  retires visible previews, metadata, and actions without erasing local disk
  bytes (matching [shared image cache](#shared-image-cache) and
  [video and audio playback](#video-and-audio-playback)). Neighboring PDF pages
  in `HorizontalPager` defer remote download until settled unless already cached
  on disk. Locally staged draft PDFs and sent chat PDF attachments with a
  readable local file open directly from local storage without copying into
  `pdf_cache`. Always release `PdfDocument` after `PdfView` detaches when
  leaving, switching pages, or closing.
- **Loading and failure**: Cold remote reads use the shared 250ms threshold and
  3:4 [full-screen media skeleton](../shared/state-and-feedback.md#full-screen-media-skeletons)
  (`Loading PDF…` with animations off). Terminal load, open, and availability
  errors replace the viewport with centered copy (`Couldn’t load PDF`,
  `Couldn’t open PDF`, `Source unavailable`, `PDF unavailable`, or `You don’t
  have access to this artifact`) with no manual retry button, retaining Back
  and valid sequence paging.
- **Password unlocking**: On Android 15+ and Android 11–14 devices with SDK
  extension S ≥ 13, `PdfPasswordException` opens an `OkouConfirmationDialog`
  with a masked password field and visibility toggle, showing inline
  `Incorrect password. Try again.` on wrong attempts; cancelling leaves a
  centered locked state with an `Unlock` action. Older devices without platform
  password support show `Password-protected PDFs aren’t supported on this
  device`.
- **External links**: Intercept `onUrlLinkClicked` so only validated `http`,
  `https`, and `mailto:` destinations are permitted, always behind an
  `Open link?` confirmation dialog before handing off to the system browser or
  mail app, reporting unsupported schemes or missing handlers in the viewer
  Snackbar.
- **Sequence paging**: In mixed `HorizontalPager` sequences, lock pager swipe
  and arrow-key paging while zoomed, selecting text, or displaying a PDF modal
  dialog.

## Presentation viewer

Hosted HTML presentations (`ArtifactKind.Presentation` backed by a hosted site)
render inside the shared full-viewport `ImageViewerSurface` and 64dp
`ImageViewerToolbar` (`12dp` side insets, wide-pane `fullscreen` /
`fullscreen_exit` toggle, and **0dp stage padding** filling the safe viewport
below the app bar without an outer scrolling column), both standalone and inside
mixed `HorizontalPager` sequences. File-backed `.pptx` presentations remain on
the standard reading/summary fallback card in `ArtifactPreview` with Save,
Share, and link controls.

- **Toolbar and browser handoff**: Place `Open in browser` (`open_in_new`) first
  in `ImageViewerToolbar`'s `more_vert` overflow menu alongside `View source
  conversation` and link actions (`Copy link`, `Share link`, `Manage access`) so
  mixed-sequence end-slot geometry stays uniform and compact `320dp` / `200%`
  layouts avoid crowding. Report browser launch failure in the viewer Snackbar
  and restore keyboard focus to `more_vert` when returning from the system
  browser while that action remains available.
- **Isolation and lifecycle**: Preserve the isolated `WebView` contract
  (server-authorized HTTPS origin only, no app token, `allowFileAccess = false`,
  `allowContentAccess = false`, `MIXED_CONTENT_NEVER_ALLOW`, no native bridge,
  same-origin top-level navigation), lifecycle `onResume` / `onPause`, deferred
  activation behind non-interactive overlays, bounded retry budget shared across
  grant and initial document loads, and `WebView` scroll-position preservation
  across foreground refreshes.
- **Loading, failure, and cold start**: Start blank on `Surface` until the 250ms
  threshold (or immediately on restored cold start via the presentation startup
  placeholder), then display a centered `16:9`
  [full-screen media skeleton](../shared/state-and-feedback.md#full-screen-media-skeletons)
  (`Loading preview…` with animations off) until `onPageCommitVisible` reveals
  the document. Show terminal grant or document failures in the shared
  full-viewport failure view. While a document remains visible, report
  background refresh failures in the bottom `SurfaceContainerHigh` overlay pill
  and dismiss that pill if the document subsequently fails.
- **Sequence paging**: In mixed `HorizontalPager` sequences, coordinate
  `WebView` touch interception per gesture against `canScrollHorizontally(-1)`
  and `canScrollHorizontally(1)`. When the hosted presentation has no
  horizontal overflow, horizontal swipes hand off to `HorizontalPager` while
  vertical scrolling and multi-touch pinch gestures remain with the `WebView`.
  When horizontally scrollable (including while zoomed), horizontal drags that
  start in a scrollable direction stay owned by the `WebView` for the full
  gesture, while a fresh drag started at either horizontal boundary releases
  interception so `HorizontalPager` can turn the page.

## Sharing and access

| Action                     | Contract                                                                                                                                                                                                                                                                                     |
| -------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Copy Link and Share Link   | Use the server-provided address for this resource and version. For private access, explain that the owner and invited people can open the link.                                                                                                                                              |
| Manage Access              | Show the object, confirmed scope, and supported choices to users with management permission. Keep the draft in the panel. Save updates the effective scope and address after confirmation.                                                                                                   |
| Open with                  | Verify original/export access for this source and reject Android package installer payloads (`.apk`/`.xapk`/`.apkm`/`.apks`, `application/vnd.android.package-archive`). Stage an authorized copy under `ArtifactShareFileProvider` with a concrete resolved MIME type (mapping generic `application/octet-stream` Office/document extensions such as `.docx`/`.xlsx`/`.pptx`/`.epub` before handoff) and launch `Intent.ACTION_VIEW` with `ClipData` and strictly `FLAG_GRANT_READ_URI_PERMISSION`. Show `Preparing to open…` while downloading, disable concurrent export actions, cancel and delete temporary files on navigation/failure, and report `No app available to open this file.`, `Couldn’t open this file.`, or `Couldn’t prepare this file to open.` in the viewer Snackbar. |
| Share Image and Share File | Verify original/export access for this source. Use readable local draft original or authorized remote original, correct filename and MIME, and a `content://` payload with temporary read grant to Android. Exported formats use their actual output. The receiving app can retain the copy. |
| Save Image and Save File   | Confirm export permissions and choose destination with the Android file picker. When writing confirms while that preview is active, show `File saved` once if neither visible result nor system feedback is available. |

File copies and later link access follow their own permissions.
Changing link scope applies to future link access. Already delivered
copies are held by their recipients. An image operation applies to
the current page and source. A website uses its provided current or
selected-version link.

Use standard `IconButton` and `DropdownMenu` entries. Share link and Manage
access follow the shared
[visibility scope and confirmed link](../shared/components.md#visibility-scope-and-confirmed-link)
contract used for [conversation sharing](conversation.md#share-conversation).
Prefetch link visibility when an interactive artifact preview becomes active
(excluding adjacent pager pages and non-interactive underlays), and retain
confirmed link access in memory for the current workspace session (cleared on
workspace exit, access revocation, or resource replacement). Reopening link
controls while confirmed access is available shows the confirmed actions
immediately without replacing them with `Checking access…` while revalidating
in the background; transient background failures keep confirmed actions usable,
revocation or a reassigned site identity clears stale access immediately, and
an active draft edit is preserved across background revalidation. Show
`Checking access…` while waiting only when access has not yet been confirmed or
after an unconfirmed save, and resume a failed access read when the panel
returns to the foreground. Current access and the Android
share title describe the confirmed audience. For workspace and public links,
include the confirmed member or link role when available. Invited people
includes the owner and individual invitees. Workspace access includes both
members and invitees. Individual grants can allow editing independently of
the member role. Keep invitations intact.

For files and managed sites that report roles, use a second selectable group
of wrapping `SettingsRadioRow` controls under a `titleSmall` heading naming
the audience. Viewer allows viewing and Editor allows changes to the original.

- On entry to workspace access, require a Viewer or Editor selection before
  enabling Save. Explain that it replaces any previous workspace role, which
  can survive a switch to restricted access.
- When switching to Anyone with the link, explain that the link starts with
  Viewer, even for invited editors. Offer role selection only after public
  access is confirmed. While public, the link role applies to invitees too.
  Before leaving public Viewer access, explain that invited editors regain
  editing under Invited people and can edit even with a Viewer workspace
  role. Describe the rule without assuming anyone has been invited.
- Never carry a draft role across audiences. Returning to the current scope
  restores its confirmed role. Private access has no audience role.
- A role change alone enables Save. Recheck the scope and role before each
  role-only write, including automatic retries. If either changed, show the
  refreshed access without writing.
  While saving, disable both groups and keep Current access unchanged.
  A failed or unknown save retains the draft and restores Save under the
  shared write rules. If the result is unknown, show `Couldn’t confirm access.`
  in the supporting color. Label the scope and role `Last confirmed access`
  until a successful save or a fresh read. Selecting the former scope or role
  keeps Save available to recheck access.
- For older responses without roles, keep scope-only editing where authorized.
  Warn that returning to the workspace may restore editing. Omit role claims
  and controls. Read-only links never offer Manage access.

On preparation keep one source-bound request and retry safe retrieval
boundedly. Before Android handoff, leaving or switching item cancels
preparation for the old item. A save that completes after leaving or
switching away from its preview does not surface a stale confirmation.
Content load has its own state. In an open menu or panel place failure
near the action. A direct action failure can use one origin Snackbar.
In the preview pane, a confirmed export failure takes priority over
`Saved` and link-copy results.
If Android rejects a clipboard write, show `Couldn’t copy link.` on all
supported releases. Keep an open Share link panel and its confirmed link
visible for retry. For Copy link from the overflow menu, show the failure in
the originating preview Snackbar. Switching previews retires pending copy
feedback. On Android 12L and earlier, a successful copy shows the app’s
confirmation. Android 13 and later show the system clipboard confirmation.
On downgraded preview-only access, mark `Preview only` and keep permitted
preview, source and link actions. Disable original-dependent exports
by capability. System share handoff confirms Android received the
payload. The destination app presents its own send result. Closing or
cancelling system UI restores item, zoom, scroll and focus.

## Acceptance scenarios

- Open a single reply image and browse a reply with mixed media and cards.
  Check a table of video links followed by an image and a file. Swipe from
  the image to the last clip and back. Open that clip from its appended
  card and its table cell, checking for the same neighbors and no duplicate.
  Verify `Reply content` throughout. Open staged images, then open them
  from a sent message. Check for `Unsent images` and `Message attachments`
  respectively. At 320dp and 200% font scale, check that long labels
  ellipsize on one line, retain their accessible text and leave room for actions.
- Open an image, return before the opening settles, and reopen it. Check the
  centered fade and scale in LTR and RTL, with the source staying in place.
  Check immediate settlement at zero animation scale. Swipe to an adjacent page
  at fit, pinch and pan, and expand or collapse on a wide window. Check that
  these actions preserve their own motion and viewport state.

- Open the same canonical artifact reference from a relative path, configured
  app/API origin, trusted host variant, and preview origin. Verify the same
  file identity, preview fragment, authorized thumbnail and original. Keep signed
  external files on direct transfer, and reject authenticated upload links from
  other trusted frontends as well as unrelated origins.
- Open a document from Chat resources and tap an inline image. Verify that
  the heading changes from `Chat resources` to `Document media`. Go back
  to the document and check that `Chat resources` returns. Go back to the
  list. Each exit preserves visible content and restores the reading
  position and opening control.
- Expand the source of a Mermaid diagram, follow a file link below it and
  go back. Repeat with a chat link at the end of the document. Verify the
  source is still visible and each link returns to its screen position.
- Scroll all the way to the bottom below an expanded Mermaid diagram,
  including the padding after the last line. Swipe two pages away and back.
  Verify the last line stays in place and the source stays open. Repeat
  with a table and long code on a trip to the adjacent file.
- Follow a file link below a paragraph of local times at the end of a
  document. Go back and verify the times and link keep their positions.
- Follow a file link, then follow a second file link inside it. Press Back
  and verify the second file replaces the single overlay and Back returns
  directly to the opening document with focus restored on its opener link.
- Open a linked file or viewer from a document, replace or revoke the
  opening document, and verify the overlay closes to show the updated
  document state.
- Open a published website from its preview in the system browser. Fail
  the launch and verify the preview Snackbar appears while the existing
  preview content and action stay available.
- Compare document, hosted presentation, `.pptx` file presentation, website with
  and without cover, photo, audio, video, and video avatar from chat, results
  and directory. Verify variant, full-viewport 0dp stage framing for spatial
  media and hosted presentations versus 768dp reading/summary framing, overflow
  `Open in browser` / source navigation / browser-return focus, read failure,
  and preservation of permitted actions.
- Open a hosted HTML presentation in portrait phone, wide split pane (including
  expand/collapse), short landscape (`w720dp-h360dp`), mixed `HorizontalPager`
  sequence, and restored cold start. Verify 0dp stage fill below the 64dp
  toolbar, blank-then-250ms 16:9 skeleton before `onPageCommitVisible`,
  `WebView` scroll preservation across foreground refresh, bottom refresh-error
  pill clearing on terminal document failure, per-gesture horizontal boundary
  handoff between `WebView` and `HorizontalPager` (non-overflowing pager
  swipes, in-bounds horizontal/vertical/pinch retention, edge-start pager
  handoff), and Back / `more_vert` focus continuity.
- Open a video `Avatar` artifact from the catalog, workspace search, and chat
  resources (single view and mixed sequence). Verify it retains its `Avatar`
  label and `videocam` icon in lists, forwards its poster thumbnail and
  `updatedAt`, and opens in the full-screen video viewer with playback controls
  instead of a blank page.
- Open valid, malformed, ragged, and over-budget `.csv`, `.tsv`, `.json`, and
  code/configuration files (`.yaml`, `.xml`, `.toml`, `.ini`, `.env`, `.kt`,
  `.py`, `.ts`, `.sh`, `Dockerfile`, `Makefile`, plus `.html` inside ZIP
  archives) from workspace artifacts, chat resources, local draft or mail
  attachments, and recursive ZIP entries. Verify native Material 3 table
  rendering (header shading, alternating rows, content-aware column widths,
  `Copy table` TSV clipboard and Snackbar feedback), 2-space formatted
  syntax-highlighted LTR JSON cards, and syntax-highlighted LTR code/config
  cards (resolved language header, tab-aligned display, raw source `Copy code`
  clipboard and Snackbar feedback, `>= 4.5:1` contrast across all palettes),
  clean fallback to raw selectable text on blank, malformed, or over-budget
  inputs, NUL-byte binary payload rejection across remote/local/ZIP reads,
  standalone `.html` exclusion, per-gesture horizontal boundary handoff inside
  `HorizontalPager` (mid-drag/fling containment without accidental page swipes,
  fresh edge-start swipe handoff to adjacent items in LTR and RTL), passive
  neighbor non-interactivity, and readable layout at 320dp, 200% font scale,
  light/dark themes, and RTL locales.
- Open remote unsupported Office/binary files (`.docx`, `.xlsx`, `.pptx` served
  as `application/octet-stream`), previewable remote files, ZIP archive entries,
  and full-screen local previews. Verify `Open with` appears in `more_vert` for
  all exportable non-installer files and as a centered `OutlinedButton` below
  unsupported/oversized fallback copy, launches `Intent.ACTION_VIEW` with a
  read-only `ArtifactShareFileProvider` `content://` URI and concrete resolved
  MIME type, shows `Preparing to open…` and disables export actions while
  downloading, cancels and removes temporary files on Back/page-switch/failure,
  reports distinct Snackbars for missing handler, denied access (withdrawing
  export actions on 403), and download failure, and hides `Open with` for
  `previewOnly` items, encrypted/unsafe ZIP entries, and Android package
  installers (`.apk`/`.xapk`/`.apkm`/`.apks`,
  `application/vnd.android.package-archive`).
- Open an Image-kind result in the Images filter and file-kind
  media from All and Files. Check the loaded order and pagination,
  selection and toolbar stability and original entry restoration.
- Open photo, wide image and long EXIF-oriented original from each
  viewport. Verify 0dp fit padding and identical skeleton size in
  light and dark. Exercise partial reveal, reverse, cancel, zoom,
  original upgrade, pane expand, and TalkBack at limits.
- Hold an image read without a thumbnail and a video metadata read without
  a playable source. At startup and after a swipe settles, verify the active
  page pulses over 1.6s without visible text or, with animations off, shows
  the correct static loading label. Check for one polite announcement in
  either mode. Adjacent placeholders stay static, blank and silent. Check
  wrapping at 320dp and 200% font scale in light and dark themes.
  Compare the play badge on a paused video, an inline video tile, and a sent
  video attachment tile against the shared color exception.
- Open a PDF from Artifacts, Workspace Search, Chat Resources, a sent chat PDF
  attachment, and a staged composer draft PDF. Verify full-screen native
  rendering (scroll, pinch zoom, text selection), password unlock (valid,
  incorrect, cancel/re-unlock, and unsupported-device message), external link
  confirmation and scheme rejection, Save/Share actions, mixed-sequence pager
  locking while zoomed, immediate `PdfDocument` release on dismissal, and
  visible preview and action retirement on revocation without erasing
  app-owned disk cache bytes.
- Compare no thumbnail, missing original, successful original,
  terminal original failure, and access loss during preparation.
  Preserve allowed content and Back. Leave or change pages during a pending
  save or share and verify it does not surface a stale `File saved` banner on
  another preview or on return. If an export failure arrives over `File saved`,
  show the failure immediately and retire the interrupted notice.
- Compare a private original export, workspace link, and preview-only
  resource. Verify the confirmed permission and selected version, and
  dismissal of the native chooser to the same view.
- Compare Share link and Manage access in light and dark, including at 320dp
  and 200% font scale. Check all three descriptions and the source workspace
  name, initial selected-row focus, URL wrapping, and stable action and
  status placement during a permission change.
- Open a workspace file at 320dp width and 200% font scale with the Viewer
  role. Before any gesture, check that the sheet has expanded, the selected
  workspace row is in view and Save is visible. Scroll to Editor and check
  that Save remains visible and becomes enabled when the role changes.
- With an invited editor, restrict a workspace-editable file. Verify Invited
  people and the owner and invitee copy explanation. Return to workspace and
  choose Viewer explicitly. Check the member role and the distinct invitation.
  Repeat for a hosted site, retaining the selected version and address.
- Enter public access from an editable workspace with an invited editor.
  Check that Viewer applies to the invitee. Check the explanation before
  switching to Invited people or workspace Viewer, then verify that each
  restores editing for the invitee without changing the invitation.
  Return to public Viewer and change only the role to Editor.
  Verify selected and disabled radio semantics,
  wrapping, keyboard reachability, and the confirmed summary before and after
  Save. Reject a save and retry. Change scope elsewhere before a role save and
  verify it cannot reopen the old scope on detecting the change. Repeat
  with access restricted while a rate-limited role change waits to retry.
- Compare a role-less owner response, a legacy read-only deployment, and a
  private conversation. Check available actions, absence of guessed roles,
  and the owner-only conversation default.
- Open an artifact preview, wait for link prefetch to complete, open the
  overflow menu, dismiss it, reopen it, and leave and return to the same
  preview. Verify `Copy link` / `Share link` / `Manage access` appear
  immediately without `Checking access…` while subsequent opens revalidate in
  the background, that revocation or a reassigned site identity clears stale
  access immediately, and that non-interactive underlays do not prefetch.
- Lose a visibility response. Verify the selected draft remains editable,
  the old scope is no longer labeled current, and reopening reads visibility
  before offering link actions.
- Reject Copy link in a private Share link panel, then retry. Verify the
  address stays visible, the inline error reserves the same action position,
  and the panel closes after a successful copy. Reject Copy link in the
  overflow menu and verify the preview Snackbar takes priority over a copy or
  save confirmation. Switch previews during a copy and check that no result
  appears on the new preview.
- Open a ZIP archive containing root files, nested subdirectories, images,
  PDFs, Markdown/CSV/JSON files, encrypted entries, unsupported binaries, and a
  nested `.zip` (including multi-level nesting) from Artifacts, Workspace
  Search, Chat Resources, message links, and local draft or mail attachments.
  Verify the directory-grouped flat `SegmentedListItem` layout (no heading for
  root or root-only archives), single-line `OnSurfaceVariant` summary, tapping
  any entry to enter the nested `HorizontalPager` with archive filename
  `scopeTitle`, swiping across every entry in flattened order, entry-level
  Save/Share gating (`!previewOnly && !encrypted`, no parent link controls),
  unbounded nested ZIP recursion, scroll and keyboard focus restoration to the
  settled entry on Back, immediate temporary file cleanup on pop/close/access
  revocation, pre-download and streaming `> 32 MiB` rejection, corrupt-cache
  eviction with Save/Share original preserved, neighbor `cachedOnly` prefetch,
  and ZipSlip/zip-bomb fail-closed handling.
