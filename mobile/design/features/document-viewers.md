# Document viewers

Use [Artifacts](artifacts.md#preview-framing-and-containers) for access,
framing, Details and recovery across remote files, chat, draft and mail
attachments and archive entries. [Media viewers](media-viewers.md) covers
images, playback, PDFs, hosted sites and presentations.

## Markdown documents

Use the selectable [conversation Markdown reader](conversation-content.md) with
the text limits below. `Copy content` copies Markdown source. Keep document
links inline.

On Android render headings, GitHub-flavored Markdown, inline HTML, math,
tables, code cards with Full Code and Mermaid diagrams. Show static
`html-preview` for active workspace documents and the code card for local
attachments or unavailable rendering.

Open linked media, Full Code, diagrams and artifacts one level above the
document. Replace that layer on further links. Back restores the reading
position and focused link.

## Structured text, code, and configuration documents

Use selectable monospace for plain text, logs and formatted JSON. Keep
standalone HTML out of the text reader. Offer
[permitted handoff](artifacts.md#waiting-and-failure) for binary or unsupported
files.

### Reading and copying

- **Android** shows text up to 256 KiB in full. For larger files show the
  leading 256 KiB with a
  [status banner](../shared/components.md#status-banners) identifying the
  visible portion and known total size. Mention saving or opening only when
  permitted. Export still acts on the full file.
- For settled, nonempty, exportable Android Markdown and plain text including
  raw fallbacks, offer `Copy content` or `Copy preview` for a partial document.
  Omit the notice from copied text. Code, JSON and tables use their own copy
  controls.
- **iOS** reads text and CSV up to 2 MiB. Larger restricted files show
  `Preview unavailable` and `This file is too large to preview.` For exportable
  files keep download available with
  `This result is too large to read in the app. Download it to share or save to Files.`
- iOS displays plain text, logs, XML, YAML, TSV and sorted-key JSON in a
  two-way scrolling reader with `Copy content`. Use Quick Look for source,
  Office and other system-supported formats. Use the standard unavailable state
  if the system cannot open the file.

### Code and JSON cards (Android)

On Android, use the [code presentation](conversation-content.md) with a fixed
language label, `Copy code`, and `Wrap lines` (`wrap-text`). Start with
horizontal scrolling. Wrapping keeps the active match visible and leaves
selection, [Quote](artifacts.md#text-selection-quoting-into-chat), and copied
content unchanged. Use a neutral selected toggle. Plain text and logs wrap by
default.

- Highlight recognized code and configuration in left-to-right order. Display
  tabs as four spaces and preserve original text on copy. Omit a partial final
  line from a clipped multiline code preview.
- Format JSON, HAR and GeoJSON with two-space indentation and original key
  order. For partial JSON show only complete values without inventing closing
  punctuation.
- Use wrapped, selectable raw text for unusable formatting, including invalid
  JSON, blank code or excessively long lines. Keep the partial-preview notice
  when applicable.

## Tabular data previews

Use two-way scrolling, SemiBold headers, selectable body cells and alternating
row shading. On iOS a CSV table has `180`-wide columns and supports up to
10,000 rows and 256 columns within the text size limit. `Copy content` copies
raw CSV.

### Interactive tables

Android CSV, TSV and SQLite previews share a limit of 64 columns, 500 rows and
4,000 cells. Show the visible scope above a limited preview. Limit SQLite cell
previews to 1,024 characters. Keep headers and column widths stable through
sorting and filtering. Use tabular figures and reserve `20` for the sort mark.

- With multiple rows make header controls keyboard accessible and announce
  column and sort order. Cycle unsorted → ascending → descending → unsorted. A
  new column starts ascending. Use ink `arrow-up` and `arrow-down`.
- Sort loaded numbers by value and text without case. Keep ties in original
  order, with blanks and `NULL` last. In mixed columns order numbers, text,
  then binary data.
- [Find](artifacts.md#find-and-filter-in-previews) filters within the loaded
  rows, highlights hits and preserves the current sort. Show `No matching rows`
  under the header when empty. `Copy table` includes the full previewed table.
  Select all includes all body cells in the current result, even offscreen.
- CSV and TSV use a table card with fixed format and copy controls, `64–240`
  column widths and `12` cell padding. Scroll continuously. Show complete
  records only. Fall back to selectable text for malformed, empty, uneven or
  overly wide data, or a partial preview with fewer than two complete rows.

## Document structure (Android)

On Android, offer `Source` and `Structure` tabs for complete supported JSON,
HAR, GeoJSON, YAML, XML, and TOML documents with navigable content (iOS uses the
two-way reader or Quick Look above). Start on Source. Leave partial, invalid or
unsupported documents in their regular preview. Keep language and full-code copy
in both tabs. Keep wrapping, selection and Quote in Source.

- Show ordered, left-to-right monospace keys, values and child counts. Cap
  indentation on phones. Give each branch a disclosure chevron and accessible
  state. Offer `Expand all`, `Collapse all` and previous and next controls for
  long lists.
- Tap a value or long-press a branch to inspect its full path and value in a
  [panel](../shared/components.md#menus-panels-and-confirmation-dialogs). Offer
  keyboard access. `Copy path` uses zero-based array positions, quotes
  ambiguous keys and numbers repeated XML elements from one.
- `Copy node` copies the value or subtree. Preserve list boundaries,
  significant line breaks and references. YAML and TOML copies may reformat
  content and omit comments. Use full-code copy for original formatting.
- `View in source` closes Find, reveals the corresponding text and highlights
  it until the next search or departure. Returning keeps the reader’s position.
- Search keys and values even inside collapsed branches and other pages. Reveal
  the hit and its ancestors temporarily. Restore manual expansion on close.
  Exclude controls, counts and paths.

## Diff and patch files

Show complete unified diffs in one selectable code card. Preserve preamble,
source order, file headers, hunk ranges and signs. Color full lines including
wrapped continuations (`#D9F1DF` / `#173C2A` for additions and `#FBE0DE` /
`#512828` for deletions in light / dark with `OnSurface` text; `state-pressed`
for file headers, `state-selected` for hunk headers, and a `3`-unit
`OnSurfaceVariant` start rule on the selected header). Find takes priority. Keep partial or
unrecognized patches in ordinary code or text view.

Place `Jump to change` (`chevron-down`) below the reading area with position
and filename when space permits. `Previous change` and `Next change` move
across files independently of Find. Disable them at the ends. Mark the selected
header and reveal the whole final hunk when it fits.

Group destinations by readable path with per-file addition and removal counts
in the [choice panel](../shared/components.md#switches-and-single-choices).
Give metadata-only changes one file-header destination. Preserve original paths
in the document. Omit navigation counts from search, selection, Quote and copy.

## Archives

Inspect archives up to 32 MiB and 2,000 entries. Both platforms support ZIP.
Hide macOS metadata, exclude unsafe and absolute paths and support local
search.

### Android archives

Use `Archive` (`file-archive`) for ZIP, supported ZIP packages, TAR, compressed
TAR and GZip. Show standalone GZip as one entry unless it contains TAR. Keep
Android app packages, office documents and ebooks in their own file flows.

- Limit expanded TAR and GZip content to 128 MiB. Reject unsafe paths, links
  and devices. Keep encrypted entries locked without hiding safe siblings.
  Use the archive empty state for oversized, empty, corrupt or unsafe input.
  Add a banner if every entry is encrypted. Preserve permitted original export
  and withhold `Open with` during inspection or when unsafe.
- Summarize count, expanded size and any encrypted count. Show root files
  first, then alphabetical relative paths with `folder` headings and
  [segmented rows](../shared/components.md#list-rows-and-segmented-lists). Pair
  each kind glyph with a two-line name, size and chevron. Scroll summary,
  notices and entries together.
- Filter by name or relative path across the whole archive. Emphasize matches,
  omit empty groups and show `No matching files` when empty. Preserve position
  through refresh.
- Open the exact entry in a
  [nested sequence](artifacts.md#continuous-browsing). Use standard viewers,
  [Image details](media-viewers.md#image-details), Find and copy where applicable. Offer
  share, save and external opening only for eligible unlocked entries. Omit
  parent link and source actions. Partial text uses the regular ceiling.
  Authorized export saves the complete entry up to 64 MiB.
- Allow nested archives. Only the top viewer responds to paging. Back restores
  each parent’s entry, scroll, focus and filter. Close inaccessible content at
  every depth.

### iOS ZIP files

Show `Unable to preview file` with `Archives over 32 MB can’t be previewed.` or
`This archive has too many files to preview.` Skip encrypted and unsafe
entries. If none remain show `Empty archive` with
`This ZIP archive does not contain previewable files.`

Under `Files (N)` list relative paths and sizes alphabetically. Dim unsupported
rows without chevrons. Use `Search files and folders` and `No results` /
`Try another search.` Open one level with `Opening file…` for Markdown, text,
JSON and CSV up to 2 MiB, or fitted images and Quick Look PDFs up to 10 MiB.

## SQLite databases

Open recognized databases read-only up to 32 MiB. Treat unrelated `.db` files
as ordinary files. Summarize table count, view count if present and size. Show
up to 200 objects and a notice for a partial list.

- Group `Tables` (`table`), `Views` (`eye`) and `Unsupported` (`ban`). Show
  column count and row count up to `1,000+ rows` or `View`. Dim
  `Virtual table · Unsupported` without a chevron.
- Use the `database` empty state for `This database has no tables or views`,
  `Databases over 32 MB can’t be previewed` or `Couldn’t open this database`.
  Keep authorized export actions available without manual retry.
- Open a view directly in `Schema` with column information or
  `No column details available`. Offer no data rows or row actions for views.
- Open a table in a full-width [interactive grid](#interactive-tables). Show
  name, column and row summary, wide expand/collapse, `Find` when rows are
  ready, `Table schema` and `Copy table` as tab-separated text with
  confirmation. Keep the grid stable through loading and announce only
  confirmed truncation.
- Use muted italic `NULL` and `[BLOB, <size>]` even during selection. Return to
  the top on sort or filter changes. `Schema` shows up to 64 columns with
  types and primary keys. Indicate when more columns exist. Limit the grid,
  Find and copy to stored values. Back dismisses Schema, closes Find, exits
  wide fullscreen and returns to the focused overview row.

## Verification

- Verify text ceilings, exact copy scope and permitted export for partial or
  oversized files.
- Check Markdown links, code wrapping, keyboard navigation and return to source.
- Check table sorting, filters, copy, stable columns and empty results.
- Check hidden structure matches and multi-file changes without altering copied
  text.
- Verify archive limits, locked entries, unsafe paths and Back through nested
  files.
- Check read-only databases, schema-only views, unsupported objects and long
  cell values.
- Check readable contrast, large text and gesture handoff in narrow and wide
  windows.
