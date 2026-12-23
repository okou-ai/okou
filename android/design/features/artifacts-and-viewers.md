# Artifacts and viewers

Link sharing, access roles, saving, exporting, and `Open with` handoff are
specified in [Sharing](sharing.md).

## Artifact catalog

Host the artifact catalog inside the `Artifacts` category of
[Workspace search](workspace-search.md) using the shared search bar
(`Search artifacts`),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Expose type filtering (`All`, `Files`, `Websites`, `Images`, `Presentations`)
in the trailing `filter_list`
[secondary-filter menu](../shared/components.md#search-bars-and-filters).

- Group artifacts newest-first by local generation day (`Today`, `Yesterday`,
  localized month/day, year when different; omitting weekdays and empty
  groups), displaying local clock time per row. Initial loading uses a 4-row
  segmented skeleton (`8dp` below filter strip); pagination appends a trailing
  placeholder (`2dp` segmented gap).
- File-kind photos, videos, and PDFs returned under `All` or `Files` keep their
  file row type/icon and open in the image, video, or PDF viewer based on
  resolved media type. Audio remains reachable in `All`, search, and mixed
  message sequences.

## Preview framing and containers

Use identical preview and permission rules from catalog, search, Conversation
Resources, and chat cards (recognizing canonical artifact links, authenticated
uploads, hosted/published sites, and official template previews while rejecting
path traversal and serving published/public files without account credentials).
Recognize official templates by complete catalog URL. Show social images,
brand guide covers and pages, and illustration references as images. Open
official HTML embeds as published sites. Other files on the same static host
remain ordinary links.
Show a static server cover for published static HTML sites without an embedded
web view, with `Open in browser` in the toolbar. A site without a cover shows
the preview empty state (`No preview is available for this website`) with an
outline `Open in browser`; the page is never blank. Frame the cover (and any still picture in
the reading column) as the iOS result card frames its cover: the `16dp` chat
corner and a hairline `OutlineVariant` edge over the neutral `fillHover`
ground. For hosted websites and presentations,
`Open in browser` launches Android Custom Tabs with the authorized short-lived
preview URL (`pv-<token>.okou.app`) when the site requires private/workspace
authorization (preserving canonical URLs for Copy/Share and public sites, and
never loading generated `*.okou.app` sites inside `AuthenticatedWebActivity`).

| Category                | Container & viewport rule                                                                                                                                                                                                                                                                                                                                              |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Full-screen vs. panel   | Content previews open full screen on phones (`< 840dp`) and in the detail pane on wide windows (`>= 840dp`, with `fullscreen` / `fullscreen_exit` expand/collapse). Action-confirmation flows (Mail review, Share preview) and unpreviewable ephemeral local files stay in the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs). |
| Spatial & canvas media  | Images, videos, video avatars, PDFs, and hosted HTML presentations use the `64dp` media viewer toolbar with **0dp stage padding** below the bar.                                                                                                                                                                                                                       |
| Linear reading content  | Markdown, plain text, CSV/TSV, JSON, code, configuration, archive listings, and SQLite database overviews center a reading column up to `768dp` (`20dp` phone / `32dp` wide horizontal insets, `16dp` top, `24dp` bottom).                                                                                                                                             |
| Light media & fallbacks | Audio, published website covers, `.pptx` presentations, and unsupported file fallbacks use the centered reading frame and shared controls.                                                                                                                                                                                                    |
| System bars             | Always keep status and navigation bars visible within safe insets (no immersive hiding).                                                                                                                                                                                                                                                                               |

- **Opening and leaving:** Every preview, of any kind and from any place, rises
  from the bottom over the page that opened it and leaves the same way. Pulling
  it down moves it with the finger over a fading scrim; letting go past `30%` of
  its height, or flicking down, closes it, and anything less returns it. Text
  scrolls first: only a drag that begins at the top pulls. A zoomed picture or
  PDF, an open Find bar, a sideways drag and a pinch keep their gesture. Hosted
  slides take every drag themselves, so they are pulled by the toolbar.
- **Toolbar:** Back, then the open file's name, start-aligned in the shared top
  bar title style on one line. A long name shortens in the middle, so its
  extension stays readable; the full name stays accessible. It changes when the
  page settles. While the file is unknown the bar names the list it came from
  (`Artifacts`, `Search results`, `Chat resources`). `Share file`/`Share image`
  stands in the bar, as on iOS. A page with nothing to share, such as a website
  or hosted slides, has `Open in browser` in that place.
- **Reading pages have no header.** The content starts `16dp` below the bar.
- **Menu (`more_vert`):** Only authorized actions, and no menu when there are
  none: `Find` first whenever the active preview has ready searchable or
  filterable content ([Find and filter in previews](#find-and-filter-in-previews)),
  then `Copy content` or `Copy preview` for eligible text, `Details`
  ([Image details](#image-viewer) for images), `Open in browser` when Share has
  the bar, `Open with`, `Save file`/`Save image`, `View source conversation`
  (which restores the exact item on Back), and link/access actions.
- **Details:** The shared sheet with the filename and
  [read-only detail cards](../shared/components.md#read-only-detail-cards):
  kind, creation time, `Preview only` when restricted, and the source
  conversation. Local files and archive entries show their kind and size. It is
  absent while a file is read, after a refusal, and for a locked entry.
- **Page actions:** An unsupported file offers a centered `Open with` below the
  status copy when permitted, or `Open in browser` when it lives on the web.
  These are iOS `OkouButtonStyle` compact outline buttons: a `14dp` corner on
  the page ground inside a gray-400 hairline, an ink `15sp` semibold label,
  `12dp` by `8dp` padding, the `48dp` target, and half opacity when disabled;
  never an amber label.
- **Waiting & failure:** Hold type geometry through the `250ms` threshold on
  the neutral `fillHover` ground (`8dp` corner, iOS `OkouPictureLoading`) with
  the skeleton shimmer crossing it; on terminal failure show the preview empty
  state (iOS `OkouEmptyState`): the kind's `24dp` glyph in `OnSurfaceVariant`
  on a `52dp` `fillHover` circle, `16dp` above `Couldn’t load preview`, `No
preview is available for this file`, or `Source unavailable` in `17sp`
  medium `OnSurface` (at most `300dp` wide inside `24dp` padding), and its
  outline actions `16dp` below. It is never red. A failed read of any kind
  offers `Try again`, except when the file was refused, deleted or cannot be
  shown, where reading again cannot help. `Open with` stands beside it whenever
  export is allowed. Local files and archive entries offer `Open with` only. Keep
  authorized export and source actions available. Overlay export progress
  (`Saving file…` / `Preparing to share…` / `Preparing to open…`) and Snackbars at
  the bottom without shifting reading content.

## Continuous browsing

Opening an item locks a browsable sequence to its originating list, reply,
message, draft, or document order (preserving the snapshot on screen at tap
time, deduplicating repeated links for the same artifact to its first position,
and returning to the original opener on Back even if the underlying list
shifted). Restore its position for touch and its position and focus for keyboard
navigation.

- **Count:** More than one item shows `2 / 5` as iOS does: a `12sp` tabular
  caption in a flat floating capsule (`12dp` by `4dp` padding) `8dp` above the
  bottom inset, or above video controls and the diff bar. It takes no touches,
  and feedback pills stay above it. A list that can still load more shows no
  count, because its total is unknown.
- **Paging & gesture handoff:** Swipe continuously between items while letting
  zoomed images, zoomed/selecting PDFs, horizontal scroll regions (tables, code
  cards, wide math, CSV/TSV, JSON, hosted presentations), and media scrubbers
  own gestures that begin while scrollable in the drag direction; a fresh drag
  started at either horizontal boundary hands off to page turning. Support
  keyboard arrows and TalkBack previous/next actions.
- **Neighbor loading & pagination:** Prioritize the active page and prepare
  immediate neighbors from cache without auto-playing adjacent audio/video or
  unsolicited remote downloads for uncached PDFs/archives. Request additional
  directory pages seamlessly at loaded boundaries with a small floating edge
  loader (above video controls), as iOS draws a loading page (`OkouLoadingRow`
  in `OkouFloatingPanelStyle`): a flat panel at the `14dp` control corner on the
  [floating control](../shared/components.md#floating-controls) fill and edge,
  holding a `36dp` line with `16dp` side padding around a `16dp` `OnSurfaceVariant`
  spinner, and `Couldn’t load more` as one `15sp` `OnSurfaceVariant` line in
  the same panel on tail failure. Revocation
  or replacement retires restricted previews immediately while leaving valid
  neighbors browsable.

## Find and filter in previews

Provide a unified in-preview Find and filter bar across remote artifact
previews, local draft and Mail attachment previews, nested archive entry
previews, and SQLite table and view detail overlays whenever the active page
has ready searchable or filterable content: PDFs (when text search is supported
by the device), archives, CSV/TSV tables and SQLite tables/views with loaded
data rows, Markdown documents, formatted JSON, syntax-highlighted code and configuration files, and
non-empty plain text and logs. Hide `Find` on images, audio, video, hosted
presentations, websites, SQLite database overviews, loading
states, empty tables, errors, encrypted or unsupported files, and PDFs on
devices without platform PDF search support.

- **Entry & toolbar replacement:** Place `Find` (`search` icon) first in the
  viewer overflow menu (`more_vert`) on standard previews, and directly in the
  SQLite table/view detail top bar when rows are loaded. Choosing `Find`
  replaces the `64dp` toolbar in place (`150ms` in-place fade, instant at
  reduced motion) with a docked search top bar (`Surface` container, hairline
  (`0.5dp`) `OutlineVariant` bottom divider, `768dp` maximum content width on wide
  windows):
  - Leading `arrow_back` `IconButton` (`Close find`) dismisses Find, clears
    highlights/filters, and restores focus to the `Find` trigger (`more_vert`
    or the SQLite `Find` button) when keyboard-invoked.
  - Shared Material 3 pill search input
    ([search bar](../shared/components.md#search-bars-and-filters), `Primary`
    cursor, trailing `20dp` `close` `Clear search` button when non-empty,
    placeholder `Find in preview`, `Filter files`, or `Filter rows`), updating
    results after `150ms` once IME composition commits (`0ms` on Clear).
  - Tabular `bodyMedium` `OnSurfaceVariant` counter (`current / total`,
    `current / 1,000+` when capped, `0 / 0`, or `Searching…` while a PDF scan
    has not yet reported a hit) with polite TalkBack announcements.
  - Trailing `48 × 48dp` `keyboard_arrow_up` (`Previous match`) and
    `keyboard_arrow_down` (`Next match`) `IconButton`s (`4dp` gap) in
    match-navigation modes (PDF, Markdown, formatted JSON, code, plain text), omitted in
    Archive and CSV/TSV filter modes.
  - **Responsive reflow:** Keep the search bar on one row whenever available
    width leaves at least `136dp` for the search input pill; otherwise wrap the
    counter and navigation controls cleanly onto a second row (including `320dp`
    at `200%` font scale) while keeping every interactive control at least
    `48 × 48dp`.
- **Back order & lifecycle:** Back precedence is IME → text selection → topmost
  menu or dialog → close Find → exit wide fullscreen → pop nested archive
  overlay or exit preview. Switching pager pages resets Find state and clears
  highlights cleanly. Opening an archive entry from a filtered archive
  preserves the parent archive's filter and restores focus on Back return.
- **Type-specific behavior:**
  - _PDF:_ Search incrementally across pages in cancellable batches, display
    `current / total` match counts, highlight matches across visible pages and
    the active match page using white-paper-safe multiply highlights
    ([color exceptions](../shared/foundations.md#color-exceptions)) preserved
    across light/dark theme switches, scroll to the active match on Previous/Next,
    and lock sequence paging while Find is active.
  - _Archives:_ Filter directory groups and files by case-insensitive substring
    match against filename or relative path, hide empty directory groups,
    emphasize matched characters, show `No matching files` when none match, and
    open the exact underlying archive entry regardless of filtering.
  - _CSV, TSV, & SQLite tables:_ Keep the header row intact and keep column
    widths computed from all previewed rows (including reserved sort-indicator
    space) so columns stay steady while typing or sorting; filter loaded data
    rows by case-insensitive substring match across displayed cell text,
    compose filtering with any active column sort, emphasize matched text, show
    `No matching rows` beneath the header (centered in the viewport on wide
    SQLite tables) when none match, keep any truncation notice visible, and
    keep `Copy table` copying the full previewed table.
  - _Markdown, code, formatted JSON, & plain text:_ Match case-insensitively off the main
    thread, highlight up to `1,000` matches (`SecondaryContainer` /
    `OnSecondaryContainer` for matches, and the active match as the brand
    commit, amber `primaryAction` with its ink `onPrimaryAction` label, as a
    system find marks its current match—overriding syntax token foreground colors to maintain `>= 4.5:1`
    contrast across all eight palettes), wrap Previous/Next cycling, scroll the
    active match into view vertically and horizontally, and keep any `256 KiB`
    truncation notice visible.
    - In Markdown, follow reading order through headings, paragraphs, link
      labels, quotes, nested lists, table cells (row by row), and the text
      shown in code cards. Scroll within wide tables and code cards to reveal
      the match. Keep matches within a single text run, including across
      changes in emphasis. Images and formulas separate runs. Skip hidden
      image descriptions, diagrams, embedded web content, and controls.
      Include visible fallback text and expanded source. Leave `Full Code`
      and lines available only there outside the document search.

## Text-selection quoting into chat

Eligible text-selectable previews—Markdown, source and configuration code,
formatted JSON, plain text and logs (including truncated previews and raw-text
fallbacks), CSV/TSV tables, and PDF documents—support quoting selected
passages directly into the target conversation's
[composer draft](composer.md#quoted-passages).

- **Native selection menus only:** Never add a custom floating toolbar or
  overlay. On reading-frame text, Markdown, code, JSON, and CSV/TSV previews,
  prioritize `Quote` immediately after `Copy` (`Copy`, `Quote`, `Select all`,
  and system text actions), keeping card headers and truncation notices outside
  the quoted text. On PDF previews, append `Quote` to Android's native PDF
  selection menu alongside native actions (`Copy`, `Select all`, and smart/link
  actions when offered). Omit `Quote` whenever the trimmed selection is empty
  or whitespace-only.
- **Eligibility:** Show `Quote` only when the active preview has both a
  confirmed server file identity and an authorized editable target
  conversation: the enclosing chat for previews (and their single-level linked
  document overlays) opened from a chat message or Conversation Resources, or
  the authorized source chat for previews opened from the Artifacts catalog or
  Workspace search. Hide `Quote` on extracted archive entries, unsent local or
  restored draft attachments, published or external links without a server file
  identity, revoked/unavailable previews, linked document overlays opened from
  the Artifacts catalog or search, New Chat, For You, active share selection,
  and drafts that are uneditable on Android.
- **Draft handoff and Back behavior:** Tapping `Quote` appends the selected
  passage verbatim with its artifact filename source (without modifying the
  quoted text or adding synthetic page markers), clears the text selection,
  and opens the target chat with the new quote's note editor focused and
  scrolled into view. Quoting from an in-chat preview or Conversation
  Resources closes the preview back to that chat without returning focus to
  the opening card or overflow button; quoting from the Artifacts catalog or
  Workspace search navigates to the source chat so System Back returns to the
  exact artifact preview and reading position for multi-passage quoting.

## Document and archive viewers

### Markdown documents

Render Markdown files from any source in the shared selectable reader using
[Conversation content](conversation-content.md) rules (headings, GFM, inline
HTML, math, native tables, code cards with Full Code, Mermaid diagrams, and
static `html-preview` when enabled for workspace documents—deferring HTML
rendering until active/settled and falling back to code cards in local
attachments or when disabled). Keep document links inline (never message/action
cards); open inline media galleries, Full Code, diagrams, and linked artifacts
in a single terminal overlay level (replacing in place on chained artifact
links rather than nesting deeper), restoring the exact document scroll position
and focused link on Back.

### Structured text, code, and configuration documents

Render CSV, TSV, JSON, plain text, logs, Markdown, and common source code and
configuration files in the centered reading frame across remote artifacts,
message links, chat attachments, local draft and Mail attachments, and archive
entries (rejecting binary files containing NUL bytes in the loaded
prefix and keeping standalone `.html`/`.htm` outside document preview so
hosted/static sites keep their own boundary). Files up to `256 KiB` load in
full; larger text documents load a `256 KiB` head-only prefix (using HTTP
`Range` on remote files with bounded streaming fallback when an origin ignores
`Range` and clean handling for `0`-byte responses), trim any incomplete
trailing multi-byte UTF-8 sequence, and display a concise truncation notice
above the body as a status banner (iOS `OkouBanner` `.status`: the card ground
inside a hairline `OutlineVariant` edge at the `16dp` chat corner, `12dp` by
`10dp` padding, a `16dp` `info` glyph centred on the first line `8dp` before
one `13sp` (`18sp` line) `OnSurfaceVariant` sentence; never a tinted fill).
Truncation notices report the shown byte or row scope and total file size when
distinct and known, and mention saving or opening the file for full content
only when original export is authorized (omitting export guidance when
`Preview only` or non-exportable). Full-file `Save file`, `Share file`, and
`Open with` actions remain unaffected on truncated previews.

- **Copying a document:** After paging settles, offer `Copy content` for
  nonempty, exportable Markdown and plain text, including raw text fallbacks.
  Copy the Markdown source. For truncated text, use `Copy preview` and copy
  only the prepared prefix, excluding the notice. Remove the action when the
  page or access changes. Code, JSON and tables keep their own copy actions.
- **Wrapping lines:** Code and formatted JSON cards place a `Wrap lines`
  toggle (`wrap_text`) beside `Copy code`; its on state is the neutral
  `SecondaryContainer` layer with an `OnSecondaryContainer` glyph, never amber. Each document starts with horizontal
  scrolling. Wrapping fits lines to the card and hands horizontal swipes to
  the pager. Preserve the current Find match in view and keep soft breaks
  out of selection, Quote and copied text. Plain text and logs already wrap.
- **CSV & TSV:** Render bounded valid tables natively as the web's Markdown
  table (iOS `OkouMarkdownTableStyle`: `8dp` card inside a gray-400 hairline,
  fixed `CSV`/`TSV` + `Copy table` header, content-aware `64–240dp` columns
  reserving `20dp` for the sort indicator when sortable, `15sp` cells with
  `12dp` padding on every side, as iOS's CSV reader, SemiBold header row on
  `fillSelected`,
  every second data row on `fillHover`, no row dividers, tabular numerals
  (`tnum`) on numeric cells, body text selection, boundary gesture handoff).
  When a table has more than one data row, tapping a column header (excluded
  from body text selection, `>= 48dp` row height, keyboard focus outline,
  localized TalkBack sort state and action labels) cycles in-memory sorting on
  the loaded rows: `Unsorted → Ascending → Descending → Unsorted` (tapping a
  different column starts at `Ascending`), displaying a `16dp` `OnSurface`
  `arrow_upward`/`arrow_downward` indicator beside the active header text
  (sorting is a view state, not a commit, so it is never amber).
  Numeric values sort numerically with exact 64-bit integer precision, text
  sorts case-insensitively, blank cells always sort last in both directions,
  ties preserve original row order, and sorting composes cleanly with active
  row filtering. When byte-truncated, discard
  any incomplete trailing record at EOF (preventing partially cut cells in the
  final column) and require at least two complete rows; stop cleanly once
  complete rows reach the `500`-row or `4,000`-cell budget and show a
  row-truncation notice instead of collapsing to raw text. Fall back to raw
  selectable text when empty, malformed, ragged, or exceeding `64` columns.
- **Formatted JSON:** Pretty-print valid JSON, HAR and GeoJSON (`2`-space indent, preserving key
  order, exact literals, and compact empty containers within depth, size, line,
  and `4,096`-character single-line budgets) in the syntax-highlighted code
  block shared with code and configuration files (iOS `OkouCodeBlockStyle`:
  `fillHover` ground, hairline `OutlineVariant` edge, `8dp` corner, `12dp` text
  padding, monospace at `14.45sp` (85 % of Body) on a `1.45` line; `>= 4.5:1`
  contrast against that ground, fixed `JSON` + `Copy code` header, LTR,
  boundary handoff). When byte-truncated, format the
  valid prefix up to the last complete value without fabricating closing
  brackets; fall back to raw selectable text on genuine syntax errors before
  EOF, single-line overflow, or zero complete values.
- **Code & configuration:** Include JSONC with comments and trailing commas,
  Protobuf source, GraphQL (`.graphql` and `.gql`), Terraform, HCL, Dart,
  PHP and PowerShell. Syntax-highlight recognized languages and config
  files (`>= 4.5:1` across all eight palettes, `4`-space tab display while
  copying original source, fixed language + `Copy code` header, boundary
  handoff, trimming an incomplete trailing line on multi-line truncated files),
  falling back to wrapped raw selectable text when blank or exceeding total
  character, line, or `4,096`-character single-line budgets.

### Diff and patch files

- Open complete unified diffs (`.diff` and `.patch`) in the code card. Keep
  the source order, preamble, file headers, hunk ranges and original signs in
  one selectable document. Group files visually at their headers. Use the
  [diff line treatments](../shared/foundations.md#color-exceptions) across
  the full width of each changed line, including wrap continuations. Over the
  code block's `fillHover` ground, file headers step up to `fillPressed` and
  hunk headers to `fillSelected`; the selected header keeps its band and gains
  a `3dp` `OnSurfaceVariant` start rule (selection is neutral, never amber).
  Find highlights take precedence. Keep the ordinary code or text presentation
  without a change index for truncated or unrecognized patches.
- Reserve a row below the scrolling reading area under a hairline divider. A
  `TextButton` with an `OnSurface` label and `expand_more` opens **Jump to
  change**. Show the selected filename where
  space allows and the current change position. `Previous change` and
  `Next change` (`keyboard_arrow_up` and `keyboard_arrow_down`) step between
  hunks across files, disabled at the ends. Keep the selection independent
  of Find and mark the selected header even if it is already visible.
  Leave room below the header to read the edits. Show the complete final
  hunk when it fits in the reading area.
- Use the [shared adaptive choice panel](../shared/components.md#switches-and-single-choices).
  Group hunks under their paths and show added and removed line counts per
  file. Show readable filenames in navigation when Git quotes UTF-8 paths.
  Keep the original spelling in the document, Find and copied text.
  Choose a file to reach its start or a hunk to reach its `@@` range.
  A metadata-only change such as a rename has one destination at the file
  header. Keep controls and counts out of Find, selection, Quote and copy.

### Archives

Inspect system-supported archives on-device using Android's built-in
`java.util.zip` codecs and the unified `Archive` type label: `.zip` and
ZIP-container packages (`.jar`, `.war`, `.ear`, `.aar`, `.whl`, `.egg`, `.cbz`,
`.nupkg`, `.vsix`, `.xpi`, `.ipa`), `.tar`, `.tar.gz`, `.tgz`, and standalone
`.gz` files (presented as a 1-entry archive list, or expanded automatically as
TAR when the decompressed stream is a valid TAR archive). Explicitly exclude
Android package installers (`.apk`, `.xapk`, `.apks`, `.apkm`) and office/ebook
ZIP documents (`.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`, `.epub`,
`.pages`, `.numbers`, `.key` and macro/template variants) from archive
unpacking even when served as `application/zip`. Enforce a `32 MiB` archive
ceiling, entry count (`2,000`) and extracted-size safety limits (`128 MiB`
total uncompressed GZIP/TAR stream ceiling with gzip-bomb rejection—with
`256 KiB` head-only truncated preview for oversized text entries while
retaining full validated extraction for exports), safe path validation
(normalizing leading `./` in TAR archives, indexing POSIX `'7'` contiguous
regular files, and rejecting traversal, absolute paths, and non-regular TAR
links/devices), non-UTF-8 filename decoding with `GB18030` fallback, macOS
metadata filtering (`__MACOSX/`, `.DS_Store`, `._*`), and ZIP encrypted-entry
detection without failing the listing. TAR entries seek directly by recorded
offset (including `.tar.gz`/`.tgz` payloads transparently decompressed by an
upstream proxy into checksum-verified plain TAR), while `.tar.gz`/`.tgz`/`.gz`
entries stream on demand without caching an intermediate decoded file on disk.

- **Directory-grouped flat layout:** Centered reading frame with a single-line `bodyMedium` `OnSurfaceVariant`
  summary (entry count, total uncompressed size, encrypted count when present).
  Root files appear first in a segmented card group without a heading, followed
  by alphabetically sorted subdirectories (`16dp` `folder` glyph in
  `quietMark` + relative path heading in `15sp` medium `OnSurface`, as iOS
  `okouSectionHeader()`, + segmented file group; omit headings for root-only
  archives). Rows follow iOS's archive list: a muted `20dp` kind glyph in the
  `28dp` leading slot, the `17sp` name (two lines) over a muted `13sp` size,
  and a muted `16dp` chevron. Oversized, empty, corrupt and unsafe archives show the preview
  empty state with the `folder_zip` glyph; an all-encrypted archive adds a
  status banner under the summary. Preserve permitted original export. Keep `Open with` hidden
  while inspecting an archive and when its contents are unsafe. A live remote
  reference can change after preview. Check the downloaded archive before
  handing it to an external viewer.
- **Recursive entry browsing:** Every listed entry opens a nested continuous
  viewer sequence (the bar names the entry, reusing standard
  viewers and wide-pane expand/collapse). Entry overflow offers Find and
  text copy when applicable, or [Image details](#image-viewer) for images, followed by
  `Open with` and `Save file`, with `Share file` in the bar (when exportable and unencrypted;
  never parent link/source actions). Nested archive entries (`.zip` and
  ZIP-container packages, `.tar`, `.tar.gz`, `.tgz`, and `.gz`) push unbounded
  child archive layers across formats on demand. Only the top viewer can
  switch entries. Wait for paging to settle before accepting a directory
  or table tap. While a child is open, keep the parent’s settled entry,
  file, inspection and Find state together. On Back, restore scroll position
  and row focus. Show the unchanged local or nested listing and filter, or
  the extracted database overview, on the first frame.
  Extract only the active settled entry. Release its temporary files on
  entry change, Back, close or loss of access. A cancelled or superseded
  extraction must discard only its own output.

### SQLite databases

Inspect read-only SQLite 3 database files (`.sqlite`, `.sqlite3`, `.db`, and
`application/vnd.sqlite3` / `application/x-sqlite3`) on-device across remote
artifacts, Markdown-linked artifacts, chat attachments, local draft and Mail
attachments, and archive entries under the `SQLite database` type label. Enforce
a `32 MiB` file ceiling, validate the 16-byte SQLite 3 header before opening
(demoting non-SQLite `.db` files back to generic `File` / unsupported preview
without mislabeling them as databases), and open exclusively in read-only
immutable mode without creating WAL or SHM sidecar files or executing view
queries during schema discovery.

- **Database overview:** Centered reading frame (`768dp` max width) with a
  single-line `bodyMedium` `OnSurfaceVariant` summary (table count, view count when present,
  and file size). Group items under `15sp` medium `OnSurface` headings (iOS
  `okouSectionHeader()`) in segmented list cards with the archive row look
  (`28dp` glyph slot, `17sp` name, `13sp` subtitle, `16dp` chevron) (`Tables` with `table_chart`, `Views` with `visibility`,
  and disabled `Unsupported` virtual tables with `block`, `38%` `OnSurface`,
  `Virtual table · Unsupported` subtitle, and no chevron), capped at `200`
  objects with a status banner when exceeded. Show column count and
  bounded row count (`1,000+ rows` cap) on table rows and column count + `View`
  on view rows. Show the preview empty state with the `database` glyph (`This
database has no tables or views`, `Databases over 32 MB can’t be previewed`,
  `Couldn’t open this database`) with no manual retry button while preserving permitted export and
  `Open with` actions.
- **Table and view detail:** Tapping a table or view opens a full-bleed (`0dp`
  stage padding) 2D scrolling data-table overlay using the detail top bar (table
  or view name, column/row subtitle, wide-pane `fullscreen`/`fullscreen_exit`,
  `search` `Find` when rows are loaded, `info` `Table schema` action, and
  `content_copy` `Copy table` TSV action with bottom Snackbar confirmation).
  Choosing `Find` replaces the top bar in place with the shared `Filter rows`
  bar (matching displayed cell text case-insensitively, highlighting matches
  inline while preserving `NULL`/`BLOB`/numeric styles, centering `No matching
rows` in the viewport beneath the pinned header when empty, keeping `Copy
table` copying the full previewed table, and following Back precedence:
  Schema sheet → close Find → exit wide fullscreen → pop table overlay).
  Tapping `Table schema` opens the shared adaptive panel titled `Schema`
  listing columns (`TYPE · Primary key` when present) and restores focus to the
  `Table schema` button on dismiss. Cap rendered pages at `64` columns, up to
  `500` rows within a `4,000`-cell budget, and `1,024`-character cell text
  previews, displaying a concise inline `bodyMedium` `OnSurfaceVariant`
  truncation notice above the grid when bounded (omitting save/open guidance
  when export is not permitted). Pin the SemiBold column header row on
  `fillSelected` (excluded from body text selection, `>= 48dp` interactive height
  when `> 1` row) above vertically scrolling alternating
  `Background`/`fillHover` rows with hairline `OutlineVariant` dividers,
  synchronized horizontal scrolling, selectable body text, italic
  `OnSurfaceVariant` `NULL`, `[BLOB, <size>]`, and tabular numerals. Tapping a
  pinned column header cycles in-memory sorting on the loaded rows
  (`Unsorted → Ascending → Descending → Unsorted`, `16dp` `OnSurface`
  `arrow_upward`/`arrow_downward` indicator, ordering `Number < Text < Blob`
  with `NULL` always last and stable tie order), composes with active row
  filtering, and returns vertical scroll to the top when sort or filter
  changes. Restore the overview row's scroll position and keyboard focus on Back.

## Media viewers

All media viewers reuse the application-owned
[disposable media cache](../shared/state-and-feedback.md#data-patterns)
(ignoring rotating URL signatures while honoring canonical file versions and
access revocation) and the
[full-screen media skeleton](../shared/state-and-feedback.md#full-screen-media-skeletons).

### Image viewer

- **Image details:** On the settled image, place `Image details` (`info`)
  first in the [action menu](../shared/components.md#menus-panels-and-confirmation-dialogs).
  Open the shared adaptive panel with the filename and scrollable
  [read-only detail cards](../shared/components.md#read-only-detail-cards).
  Allow inspection in preview-only mode without granting export. Dismiss back
  to the same image, zoom and position, restoring keyboard focus to the menu
  trigger. Keep details open when a sent attachment switches from its local
  copy to the same uploaded original. Close details on page change, file
  replacement or loss of access.
  - **Basic information:** Show original pixel dimensions in viewing
    orientation, pixel count, file format, file size, image type and known
    color space. Keep the exact byte count alongside rounded sizes. For
    archive entries use the extracted file size. Include
    `Play count` when known (including the first play, or `Infinite`).
    A single-frame GIF is static. Reduced motion does not change image type.
  - **Capture information:** Use the recorded capture time and available
    offset, camera, lens, aperture, shutter speed, ISO, focal length, 35 mm
    equivalent, exposure compensation, white balance and flash.
  - **Location** and **Other information:** Show only embedded coordinates
    and altitude, software, artist and copyright. Never request device
    location or display owner IDs or serial numbers.
  - Omit missing optional values and empty groups. Omit the group heading
    when only basic information is available. Read details on demand from
    the current original. Keep known information if metadata is unreadable.
    If only a thumbnail is available or the original cannot be identified
    as an image, explain that original image details are unavailable and
    keep the file size when known. Never substitute preview measurements.
    For SVG, use `No fixed resolution` even when the viewer renders a raster
    cover.
- **Stage:** `0dp` fit padding below the `64dp` toolbar (`Surface` background,
  `0dp` image corners/elevation, clipped zoom). Uses
  the [preview transition](../shared/motion.md) every preview has; wide
  expand/collapse reflows in place.
- **States:** Show accessible thumbnail immediately while upgrading to the
  original (preserving zoom/viewpoint); without a thumbnail, show the `250ms`
  shimmering skeleton (`Loading image…` with animations off). Terminal failure
  retains any thumbnail with a bottom `FloatingControl` `Couldn’t load
image` pill (or the shared load-failure state without thumbnail). Confirmed
  expiry/deletion/revocation shows `Image unavailable` and removes
  original-dependent actions while retaining Back and paging.
- **Animated images:** OS-supported animated images (multi-frame GIF, Animated
  WebP, Animated HEIF, and any other animated format supported by Android's
  `ImageDecoder`) decode and play automatically on the active page using their
  encoded loop count, with no playback control bar. Disable region subsampling
  for animated files so zoom never replaces playback with static tiles, pause
  animation below `RESUMED`, and hold static frame 0 on adjacent pager pages or
  whenever reduced motion is enabled.
- **Gestures & accessibility:** Native double-tap zoom/fit, pinch, pan, and
  inertia (image owns pan while zoomed; pager owns swipe at fit); preserve zoom
  point across expand/rotate. Provide TalkBack custom actions (`Zoom in`,
  `Zoom out`, `Fit image`, pan directions, adjacent pages) and keyboard
  arrow paging/panning.

### Video and audio playback

- **Full-screen video viewer:** Hosts videos and video avatars (`Avatar` rows
  keep their label and `videocam` icon) with `0dp` stage padding above a
  reserved bottom Material 3 control bar (keeping portrait and landscape frames
  unobscured, a known poster visible from opening until the first frame under the
  shared play mark, `16:9` `250ms` shimmering skeleton
  `Loading video…` on cold reads; `Video unavailable` / `Source unavailable` /
  `Couldn’t load preview` on errors).
- **Shared playback bar (video & audio):** Play/Pause (`play_arrow` / `pause`,
  replaying from start after completion), scrubbing progress slider (without
  triggering pager swipes), tabular elapsed/total time, playback speed selector,
  and player-level mute (`volume_up` / `volume_off`). Ring Play/Pause with a
  circular spinner after `250ms` of buffering instead of swapping the bar out.
  - _Playback speed:_ A `TextButton` (`labelLarge` with tabular digits, at least
    `48 × 48dp` touch target) shows the active rate (`0.5x`, `0.75x`, `1x`,
    `1.25x`, `1.5x`, `2x`) and opens the shared anchored action menu with
    radio selection (`1x` labeled `Normal`, trailing `check`) while preserving
    audio pitch. Uses `OnSurfaceVariant` at `1x`, and `OnSurface` with a
    SemiBold weight when another rate is active, never the brand amber.
  - _Mute:_ A standard `IconButton` toggles player-level mute without changing
    system media volume. Once media tracks resolve and no audio track is
    present, keep the button in place as a disabled `volume_off` control
    announcing `No audio track`.
  - _Responsive layout:_ Use a single-row bar when the width leaves at least
    `160dp` for the progress slider (such as wide detail panes and short
    landscape windows); use a two-row bar on portrait phones (full-width slider
    above Play/Pause, time, speed, and mute); and place elapsed/total time on
    its own row below the controls when narrow windows and large font scales
    (such as `320dp` at `200%`) would crowd the action row. Measure layout mode
    from reserved time and speed widths so mounting the player or showing the
    buffering indicator never jumps the bar height.
- **Playback lifecycle:** Inline/attachment video tiles start playing
  immediately on tap; catalog, search, resource, card, swiped-neighbor, and
  foreground-resumed videos open paused on the poster without fetching remote
  video bytes until Play. Speed and mute controls stay visible and usable before
  Play so users can pre-mute or pre-select speed without a layout shift when
  playback starts. Pause automatically on audio focus loss, headphone
  disconnect, page swipe, or backgrounding; keep one active player on the
  settled page and preserve per-item visit position, speed, and mute across
  pager swipes, configuration changes, and URL renewal (resetting on a fresh
  preview visit without leaking mute across items in a mixed sequence).

### PDF viewer

Render PDFs natively inside the full-screen viewer with vertical multi-page
scroll, pinch/double-tap zoom, pan, text selection, fast-scroll page scrubber,
and password unlocking (disabling form filling and image selection).

- **States:** Cold remote reads use a `3:4` `250ms` shimmering skeleton
  (`Loading PDF…`); terminal errors show centered `Couldn’t load PDF`,
  `Couldn’t open PDF`, `Source unavailable`, `PDF unavailable`, or `You don’t
have access to this artifact` with the shared failure actions. Lock pager swipe
  and arrow paging while zoomed, selecting text, or displaying a PDF dialog.
- **Passwords & links:** Prompt for locked PDFs via the shared confirmation
  dialog with masked input and visibility toggle (`Incorrect password. Try
again.` inline; cancelling shows the preview empty state with the `lock`
  glyph and an outline `Unlock` action, since Unlock only reopens the prompt;
  older devices
  without platform support show `Password-protected PDFs aren’t supported on
this device`). Confirm validated `http`/`https`/`mailto:` links behind an
  `Open link?` dialog before handing off externally.

### Presentation viewer

Render hosted HTML presentations full-viewport (`0dp` stage padding, `16:9`
`250ms` shimmering skeleton `Loading preview…`, isolated HTTPS presentation
origin with no app tokens or native bridge, same-origin navigation only,
deferred activation behind overlays, scroll preservation across refreshes).
File-backed `.pptx` files use the standard summary fallback card. Place
`Open in browser` in the toolbar (opening the authorized preview URL
in Custom Tabs and restoring focus to it on return). Report refresh
failures while a slide deck remains visible in a bottom
`FloatingControl` pill. Hand off horizontal swipes to the pager only at
horizontal scroll edges (keeping vertical scroll and pinch zoom inside the
presentation).

## Verification

- Compare previews with iOS in both themes: code and JSON blocks and CSV/TSV
  tables on the neutral layers, preview empty states with their glyph circle,
  status banners for partial previews, framed website covers and the floating
  edge loader. No amber appears outside the active Find match and filled
  primary commits (outline actions, sort arrows, the wrap toggle and the diff
  selection are ink or neutral). Viewer type follows iOS sizes 1:1 (Body
  `17sp`, Subheadline `15sp`, Footnote `13sp`).
- Check details for oriented photos with full and partial metadata, still
  and animated images, preview-only and unavailable originals. Verify
  dismissal, focus and page isolation with large text and reduced motion.
- Check multi-file diff and patch navigation, accurate counts, wrapped edit
  bands, header-like content, Find, exact source copy and incomplete patches
  on narrow and wide layouts, in both themes and at large font scales.
- Verify Artifact catalog date grouping, type filter, pagination, and preview
  framing across phones and wide two-pane expand/collapse.
- Verify continuous browsing across mixed media/documents/tables, horizontal
  boundary gesture handoff, recursive archive (`.zip`/`.tar`/`.tar.gz`/`.tgz`)
  drill-down and cleanup, SQLite database overview/table detail/schema panel/TSV
  copy/non-SQLite `.db` demotion, and Markdown single-level overlay chaining.
- Verify text-selection quoting (`Quote`) across Markdown, code/config,
  formatted JSON, truncated plain text/logs, CSV/TSV tables, and PDFs: native
  menu ordering without custom toolbars, whitespace-only omission, multi-quote
  accumulation, chat-origin close-to-composer focus handoff, catalog/search
  navigation with Back returning to the preserved preview position, and
  omission on archive entries, local/draft attachments, unavailable/published
  files, share mode, and uneditable drafts.
- Verify image zoom/TalkBack custom actions, video paused-on-entry vs.
  immediate inline Play, playback speed menu (`0.5x–2x`), player-level mute
  (including pre-play toggle, per-item persistence across pager swipes, and
  disabled `No audio track` state on audio-less videos), single-row vs.
  two-row vs. `320dp`/`200%` control-bar reflow, PDF password/link confirmation,
  presentation isolation, and shimmering vs. reduced-motion media skeletons.
- Verify in-preview Find across PDF (when search-capable), archives, CSV/TSV,
  SQLite tables/views, Markdown, formatted JSON, code, and plain text (and hidden on
  images, media, sites, presentations, SQLite overviews, empty
  tables, loading/error/encrypted states, and unsupported PDFs): overflow
  first-item entry (and SQLite top-bar entry), toolbar replacement and
  `320dp`/`200%` two-row reflow, LIFO Back precedence (Schema sheet → Find →
  wide fullscreen → exit), page-switch reset, archive filter preservation
  across entry drill-down, CSV/TSV and SQLite column sorting (`Asc → Desc →
Unsorted`, numeric precision, blank/`NULL` always last, filter+sort
  composition, `tnum` on CSV/TSV numeric cells, steady column widths, and
  full-table copy), `1,000`-match highlight cap, and white-paper PDF highlight
  persistence across light/dark theme switches.
- Verify Markdown Find in remote, local, and archive previews. Cycle in both
  directions across nested blocks, off-screen cells, and long code lines.
  Check highlighting after inline decorations, the preview limit notice,
  and that skipping non-text content leaves the counter and target aligned.
