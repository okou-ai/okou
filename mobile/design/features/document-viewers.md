# Document viewers

Catalog, preview framing, continuous browsing, unified Find, and quoting live in
[Artifacts](artifacts.md). Media, PDF, and presentation viewers live in
[Media viewers](media-viewers.md).

## Markdown documents

Both Android and iOS render Markdown files from any supported source using the
shared selectable conversation Markdown reader
([Conversation content](conversation-content.md)).

### Platform differences (Markdown documents)

- **Android:**
  - Renders headings, GFM, inline HTML, math, native tables, code cards with
    Full Code, Mermaid diagrams, and static `html-preview` when enabled for
    workspace documents—deferring HTML rendering until active/settled and
    falling back to code cards in local attachments or when disabled.
  - Keeps document links inline (never message/action cards); opens inline media
    galleries, Full Code, diagrams, and linked artifacts in a single terminal
    overlay level (replacing in place on chained artifact links rather than
    nesting deeper), restoring the exact document scroll position and focused
    link on Back.
  - Applies the `256 KiB` prefix truncation ceiling and `Copy content` /
    `Copy preview` actions described below.
- **iOS:**
  - Renders UTF-8 Markdown files up to the `2 MiB` text ceiling in a vertically
    scrollable view using the shared conversation Markdown renderer, with
    toolbar `Copy content` copying the Markdown source.
  - Single-level Markdown overlay chaining and `256 KiB` partial-prefix
    truncation are currently Android-only. Oversized Markdown follows the
    same size and export rules as plain text.

## Structured text, code, and configuration documents

Both Android and iOS decode UTF-8 plain text and pretty-printed JSON into
selectable monospace text while keeping standalone HTML files outside document
text preview so hosted/static sites retain their own viewer boundary.

### Platform differences (Structured text, code, and configuration documents)

- **Android:**
  - Renders CSV, TSV, JSON, plain text, logs, Markdown, and common source code
    and configuration files in the centered `768dp` reading frame across remote
    artifacts, message links, chat attachments, local draft and Mail
    attachments, and archive entries (rejecting binary files and showing the
    unsupported-file preview empty state with `Open with` when permitted).
  - **Truncation ceiling:** Files up to `256 KiB` load in full; larger text
    documents load a `256 KiB` leading prefix and display a concise truncation
    notice above the body as a status banner (a `TonalFill` card at the `16dp`
    chat corner, `12dp` by `10dp` padding, a `16dp` `info` glyph beside one
    `13sp` `OnSurfaceVariant` sentence; never a colored fill) reporting the
    shown byte or row scope and total file size when known, mentioning saving or
    opening the file only when export is authorized. Full-file `Save file`,
    `Share file`, and `Open with` remain unaffected.
  - **Copying a document:** After paging settles, offer `Copy content` for
    non-empty, exportable Markdown and plain text (including raw-text
    fallbacks), copying the Markdown source. For truncated text, label the
    action `Copy preview` and copy only the prepared prefix without the notice.
    Code, JSON, and tables keep their own card copy actions.
  - **Wrapping lines:** Code and formatted JSON cards place a `Wrap lines`
    toggle (`wrap-text`) beside `Copy code`; its on state is the neutral
    `SecondaryContainer` layer with an `OnSecondaryContainer` glyph, never
    amber. Each document starts with horizontal scrolling; wrapping fits lines to
    the card and hands horizontal swipes to the pager while preserving the
    active Find match and keeping soft wraps out of selection, Quote, and copied
    text. Plain text and logs wrap by default.
  - **Formatted JSON:** Pretty-print valid JSON, HAR, and GeoJSON (`2`-space
    indent, preserving key order and compact empty containers within size,
    depth, and `4,096`-character single-line budgets) in the syntax-highlighted
    code block shared with code and configuration files (`state-hover` ground,
    `8dp` corner, `12dp` text padding, monospace at `14.45sp` (85 % of Body) on
    a `1.45` line; `>= 4.5:1` contrast against that ground, fixed `JSON` +
    `Copy code` header, LTR, boundary handoff). When byte-truncated, format up
    to the last complete value without fabricating closing brackets; fall back
    to raw selectable text on syntax errors, overflow, or zero complete values.
  - **Code & configuration:** Syntax-highlight recognized programming and
    configuration languages (including JSONC, Protobuf, GraphQL, Terraform/HCL,
    Dart, PHP, and PowerShell) at `>= 4.5:1` contrast across all eight palettes
    (`4`-space tab display while copying original source, fixed language +
    `Copy code` header, trimming an incomplete final line on truncated
    multi-line files), falling back to wrapped raw selectable text when blank or
    exceeding total or `4,096`-character single-line budgets.
- **iOS:**
  - **Recognized text extensions & Quick Look fallback:** Handles `.md`, `.txt`,
    `.log`, `.xml`, `.yaml`, `.yml`, `.tsv`, `.json`, and `.csv` in the in-app
    text/table reader. Source code files, Office documents, PDFs, and other
    system-supported formats open in native **Quick Look** before falling back
    to `"Preview unavailable"`. Suggest opening in another app only when
    the file can be exported.
  - **Hard size ceiling:** Enforces a `2 MiB` hard cap for in-app text reading
    instead of prefix truncation. Oversized preview-only files show
    `"Preview unavailable"` with `"This file is too large to preview."`.
    Exportable files show
    `"This result is too large to read in the app. Download it to share or save to Files."`
    while keeping download/share available in the toolbar.
  - **JSON & plain text presentation:** Pretty-prints valid JSON with sorted
    keys in plain 2D-scrollable selectable monospace text without syntax
    highlighting, key-order preservation, or a `Wrap lines` toggle. Plain text,
    logs, XML, YAML, and TSV render in the same 2D-scrollable plain monospace
    reader with toolbar `Copy content`.

## Tabular data previews

Both Android and iOS parse CSV files on-device into a 2D scrollable table with a
semibold header row, selectable cell text, and alternating row shading.

### Platform differences (Tabular data previews)

- **Android:**
  - CSV/TSV files and SQLite table detail overlays share one tabular
    reading, sorting, and filtering contract:
  - **Budgets & truncation:** Render up to `64` columns and `500` rows within a
    `4,000`-cell budget (truncating individual SQLite cell previews at `1,024`
    characters and discarding any incomplete trailing CSV/TSV record at EOF).
    When bounded, show the truncation status banner above the table (omitting
    save/open guidance when non-exportable).
  - **Header & cells:** SemiBold column header row on `state-selected` (excluded
    from body text selection, `>= 48dp` interactive height when `> 1` row,
    keyboard focus outline, localized TalkBack sort labels) above alternating
    `Background` / `state-hover` rows (hairline `OutlineVariant` dividers in the
    full-bleed SQLite table, none in CSV/TSV cards), selectable body text,
    content-aware column widths computed from all loaded rows (reserving `20dp`
    for the sort indicator so columns never jump while sorting or filtering),
    and tabular numerals (`tnum`) on numeric cells.
  - **Sorting & filtering:** Tapping a column header cycles in-memory sorting on
    loaded rows: `Unsorted → Ascending → Descending → Unsorted` (tapping another
    column starts at `Ascending`), showing a `16dp` `OnSurface` `arrow-up` /
    `arrow-down` indicator beside the active header (sorting is a view state,
    not a commit, so it is never amber). Sort numbers numerically with exact
    64-bit integer precision, text case-insensitively, blank/`NULL` cells always
    last, and preserve original row order on ties (ordering SQLite mixed types
    `Number < Text < Blob`). Filtering via
    [Find](artifacts.md#find-and-filter-in-previews) composes cleanly with
    sorting, emphasizes matches, shows `No matching rows` beneath the header
    when empty, and leaves `Copy table` copying the full previewed table.
  - **CSV & TSV specifics:** Render in the shared Markdown table card (`8dp`
    card inside a hairline `OutlineVariant` border, `15sp` cells with `12dp`
    padding on every side) (`CSV`/`TSV` + `Copy table` fixed header, `64–240dp`
    columns, horizontal boundary handoff). Open long tables with the first
    screen of rows and load more into view as the document scrolls. Keep
    scrolling continuous. Select all includes every body cell in the current
    result, even beyond the screen. Require at least two complete rows when
    truncated, and fall back to raw selectable text when empty, malformed,
    ragged, or over `64` columns.
- **iOS:**
  - Renders `.csv` files only (`.tsv` files render as plain monospace text)
    within a `10,000`-row × `256`-column parsing cap and the `2 MiB` file cap
    using the same permission-aware size error as plain text.
  - Uses a 2D scrollable table with fixed `180pt` column widths, semibold
    subheadline header cells, selectable subheadline cells, and alternating
    `state-hover` / transparent row shading.
  - Column sorting, row filtering, content-aware widths, tabular numerals, and
    `Copy table` are currently Android-only (toolbar `Copy content` copies the
    raw CSV text).

## Document structure

Currently implemented on Android.

- For complete JSON (including HAR and GeoJSON), YAML, XML, and TOML, place
  equal-width Material 3 `Source` and `Structure` tabs inside the code card.
  Keep the selected label and indicator in `OnSurface`. Start on Source.
  Keep the language and full-code copy action in both modes.
  Keep Wrap lines, selection, and Quote in Source. Leave the existing preview
  unchanged for truncated files, invalid syntax, scalar roots, empty documents,
  unsupported constructs, and documents beyond 64 levels or 4,000 nodes.
- In Structure, show ordered, LTR monospace keys, values, and child counts. Cap
  indentation on phones. Give branches a disclosure chevron, a localized state,
  and a minimum `48dp` target. Tap a branch to toggle it. Offer Expand all and
  Collapse all. Bound the rows composed in the scrolling reading frame with
  previous and next controls for long lists.
- Tap a value or long-press a branch to inspect the full path and value. Provide
  a keyboard-accessible action for branches. Use the shared adaptive panel for
  Copy path, Copy node, and View in source. Use zero-based array indices, quote
  ambiguous keys, and number repeated XML elements from one. Copy the selected
  value or subtree. YAML node copies may reformat text and omit comments.
  Preserve list boundaries, scalar values including significant line breaks, and
  alias references. A key-value pair copied from an inline YAML list includes
  its own braces. Use full-code copy to keep the original YAML formatting and
  comments. TOML node copies normalize spelling and omit comments to keep inline
  tables compatible with TOML 1.0. Full-code copy preserves the original TOML.
  View in source closes Find and brings the corresponding source into view.
  Clear that highlight when Find opens or the page becomes inactive. Closing
  Find or returning to the page must not repeat the earlier jump.
- Find searches all keys and values, including collapsed and off-page
  descendants. Reveal the active match and its ancestors without changing manual
  expansion. Restore the user's choices when Find closes. Keep controls, counts,
  and paths out of matches.

## Diff and patch files

Currently implemented on Android.

- Open complete unified diffs (`.diff` and `.patch`) in the code card, keeping
  source order, preamble, file headers, hunk ranges, and original signs in one
  selectable document. Group files visually at headers and apply the registered
  [diff line treatments](../shared/foundations.md#color-exceptions) across the
  full width of changed lines (including wrapped continuations; Find highlights
  take precedence). Over the code block's `state-hover` ground, file headers
  step up to `state-pressed` and hunk headers to `state-selected`; the selected
  header keeps its band and gains a `3dp` `OnSurfaceVariant` start rule
  (selection is neutral, never amber). Keep the ordinary code/text view without
  a change index for truncated or unrecognized patches.
- Reserve a bottom bar below the scrolling reading area under a hairline
  divider: a `TextButton` with an accent label and `chevron-down` opens
  **Jump to change** (showing the selected filename where space allows and
  current position), paired with `Previous change` and `Next change`
  (`chevron-up` / `chevron-down`, disabled at the ends) stepping between hunks
  across files independently of Find, marking the selected header even if
  visible, and showing the complete final hunk when it fits.
- **Jump to change** uses the
  [shared adaptive single-choice panel](../shared/components.md#switches-and-single-choices),
  grouping hunks under human-readable file paths with per-file added/removed
  counts (keeping original source spelling in the document, Find, and copied
  text; giving metadata-only changes such as renames one destination at the file
  header; keeping navigation counts out of Find, selection, Quote, and copy).

## Archives

Both Android and iOS inspect ZIP archives on-device within a `32 MiB` archive
size ceiling and a `2,000`-entry limit, filtering macOS metadata (`__MACOSX`,
`._*`), rejecting unsafe traversal or absolute paths, and offering on-device
entry search.

### Platform differences (Archives)

- **Android:**
  - Inspects supported archives on-device under the `Archive` type label
    (`file-archive`): `.zip` and ZIP-container packages (`.jar`, `.war`, `.ear`,
    `.aar`, `.whl`, `.egg`, `.cbz`, `.nupkg`, `.vsix`, `.xpi`, `.ipa`), `.tar`,
    `.tar.gz`, `.tgz`, and standalone `.gz` files (shown as a 1-entry archive,
    or expanded as TAR when the inner stream is a valid TAR). Never unpacks
    Android app packages (`.apk`, `.xapk`, `.apks`, `.apkm`) or office/ebook ZIP
    formats (`.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`, `.epub`,
    `.pages`, `.numbers`, `.key`, and macro/template variants).
  - **Safety limits & states:** Enforces a `32 MiB` archive ceiling, safe path
    validation (rejecting traversal, absolute paths, and non-regular links or
    devices), `2,000`-entry / `128 MiB` uncompressed extraction safety caps
    (using `256 KiB` head-only previews for oversized text entries while
    preserving full validated export), macOS metadata filtering, and
    encrypted-entry detection without failing the listing. Oversized, empty,
    corrupt, and unsafe archives show the preview empty state with the
    `file-archive` glyph; an all-encrypted archive adds a status banner under
    the summary. Preserve permitted original export (keeping `Open with` hidden
    while inspecting an archive or when unsafe, and re-validating live remote
    archives before handing off externally).
  - **Directory-grouped flat layout:** Centered reading frame with a single-line
    `bodyMedium` `OnSurfaceVariant` summary (entry count, total uncompressed
    size, encrypted count when present). Lists root files first in an unheaded
    segmented card group, followed by alphabetically sorted subdirectories
    (`16dp` `folder` glyph in `QuietMark` + relative path section heading in
    `15sp` medium `OnSurface` + segmented file group). Archive rows show a muted
    `20dp` kind glyph in the `28dp` leading slot, the `17sp` name (two lines)
    over a muted `13sp` size, and a muted `16dp` chevron. The summary, notices,
    headings, and files scroll together. Opening a directory or filtering it
    renders only the viewport and nearby rows. Find and entry paging still
    cover the complete archive. Keep the directory's scroll position while
    the same remote archive reloads.
  - **Recursive entry browsing:** Tapping any settled entry opens a nested
    continuous viewer sequence (the bar names the entry, reusing standard
    viewers and wide-pane expand/collapse). Entry overflow offers `Find` and
    text copy when applicable, or [Image details](media-viewers.md#image-viewer)
    for images, followed by `Open with` and `Save file`, with `Share file` in
    the bar, when exportable and unencrypted (never parent link/source actions).
    Nested archive entries push child archive layers on demand; only the top
    viewer responds to entry switches. Preserve parent settled entry, listing,
    and Find state across drill-down, restore scroll position and keyboard focus
    on Back, and release extracted temporary files on entry change, Back, close,
    or access loss.
- **iOS:**
  - Supports `.zip` archives only (`32 MiB` ceiling reports
    `"Archives over 32 MB can’t be previewed."` and `2,000`-entry cap reports
    `"This archive has too many files to preview."` under
    `"Unable to preview file"`).
  - Silently skips encrypted entries and unsafe paths when reading the central
    directory; when no safe file entries remain, shows `"Empty archive"` with
    `"This ZIP archive does not contain previewable files."`.
  - Lists entries in a flat alphabetical inset-grouped list under section header
    `"Files (N)"` with an inline top search bar (`"Search files and folders"`;
    empty filter shows `"No results"` / `"Try another search."`), showing each
    entry's relative path and formatted size (non-previewable rows stay dimmed
    without disclosure).
  - Tapping a previewable entry pushes a single-level entry detail view
    (`"Opening file…"` while extracting) supporting Markdown/text/JSON/CSV
    (`<= 2 MiB`), plain fitted images in a scroll view (`<= 10 MiB`), and Quick
    Look PDFs (`<= 10 MiB`, cleaning up temporary extracted PDFs on dismiss).
  - TAR/GZ archives, directory grouping, encrypted banners/counts, recursive
    nested ZIP drill-down, continuous entry paging, and entry-level export,
    copy, or Find are currently Android-only.

## SQLite databases

Currently implemented on Android.

Inspect read-only SQLite 3 database files (`.sqlite`, `.sqlite3`, `.db`, and
SQLite media types) on-device across remote artifacts, Markdown-linked
artifacts, chat attachments, local draft/Mail attachments, and archive entries
under the `SQLite database` type label (`database`). Enforce a `32 MiB` file
ceiling, demote non-SQLite `.db` files back to generic `File` / unsupported
preview, and open strictly read-only without modifying files or running view
queries.

- **Database overview:** Centered `768dp` reading frame with a single-line
  `bodyMedium` `OnSurfaceVariant` summary (table count, view count when present,
  file size). Group items under `15sp` medium `OnSurface` section headings in
  segmented list cards with the archive row look (`28dp` glyph slot, `17sp`
  name, `13sp` subtitle, `16dp` chevron) (`Tables` with `table`, `Views` with
  `eye`, and disabled `Unsupported` virtual tables with `ban`, `38%`
  `OnSurface`, `Virtual table · Unsupported` subtitle, and no chevron), capped
  at `200` objects with a status banner. Show column count + bounded row count
  (`1,000+ rows` cap) on tables and column count + `View` on views. The preview
  empty state with the `database` glyph (`This database has no tables or views`,
  `Databases over 32 MB can’t be previewed`, `Couldn’t open this database`)
  shows no manual retry button and keeps permitted export and `Open with`
  actions available.
- **Views:** Tapping a view opens the `Schema` panel directly. Show
  `No column details available` when the view's columns cannot be resolved.
  Dismissing the panel returns to the overview. Views have no row actions.
- **Table detail:** Tapping a table opens a full-bleed (`0dp` stage padding)
  2D scrolling overlay using the detail top bar (table name,
  column/row subtitle, wide-pane `maximize-2` / `minimize-2`, `search` `Find`
  when rows are loaded, `info` `Table schema`, and `copy` `Copy table` TSV
  action with Snackbar confirmation). Show a header and rows of cell
  placeholders while reading the table. Use the stored column count, excluding
  virtual generated columns, to predict whether the preview will be truncated.
  If so, reserve the height of the localized notice above
  the grid. Only display and announce the notice once the page confirms it.
  Follow the shared
  [tabular data preview rules](#tabular-data-previews). Use `OnSurfaceVariant`
  for italic `NULL` and `[BLOB, <size>]` labels. On Android, use `OnSurface`
  for these labels while text is selected in the table. Restore the muted color
  when selection clears. Scroll back to the top on sort or filter change.
  Back follows the order
  `Schema sheet → close Find → exit wide fullscreen → pop table overlay`.
  Tapping `Table schema` opens the shared
  adaptive panel titled `Schema` listing columns (`TYPE · Primary key` when
  present) and restores focus to `Table schema` on dismiss. Include virtual
  generated columns in the schema. The grid, Find, and copy include only
  ordinary and stored generated columns. Back from table detail restores the
  overview row's scroll position and keyboard focus.

## Verification

- On Android, check the grid starts at the same height before and after a
  SQLite table loads, including when the truncation notice wraps. The toolbar
  stays available and a table within the preview limits has no banner gap.
- Verify shared Markdown rendering, UTF-8 text and pretty-printed JSON reading,
  on-device CSV 2D tables, and ZIP `32 MiB` / `2,000`-entry limits, macOS
  metadata filtering, traversal rejection, and entry search on both platforms.
- On Android:
  - Verify Markdown single-level overlay chaining, `256 KiB` text/JSON/code
    truncation notices, `Copy content` vs. `Copy preview`, and `Wrap lines`
    without polluting copied/quoted text.
  - Verify shared CSV/TSV and SQLite tabular sorting (`Unsorted → Asc → Desc`),
    exact numeric ordering, blank/`NULL` last, filter+sort composition, steady
    column widths, `tnum`, and full-table `Copy table`.
  - Verify structure tabs with JSON arrays, YAML tasks, XML siblings, and TOML
    tables (hidden matches, returning to source, node copy, truncated/invalid
    input, narrow screens, large fonts, dark mode, and keyboard access).
  - Verify multi-file unified diff grouping, wrapped line highlights,
    `Jump to change` navigation, and incomplete-patch fallback.
  - Verify recursive archive drill-down, excluded package/office formats, safety
    limits, encrypted/unsafe states, and light/dark + `320dp` / `200%` font layout.
  - Verify SQLite overview, schema-only views, stored column previews,
    disabled virtual tables, and non-SQLite `.db` demotion.
- On iOS:
  - Verify native Quick Look fallback for Office documents, PDFs, and source
    code files, and `"Preview unavailable"` for non-previewable formats.
  - Verify the `2 MiB` hard text cap with and without permission to download,
    sorted-key plain monospace JSON, `.csv` (`180pt` fixed columns,
    `10,000 × 256` cap) vs. `.tsv` plain text, and `.zip` `Files (N)` flat
    alphabetical search list (`"Search files and folders"`), silent
    encrypted-entry skipping (`"Empty archive"`), and entry detail limits
    (`<= 2 MiB` text, `<= 10 MiB` image / Quick Look PDF) with temp PDF cleanup.
