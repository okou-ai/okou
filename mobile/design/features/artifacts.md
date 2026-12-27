# Artifacts

Document, tabular, diff, archive, and database viewers live in
[Document viewers](document-viewers.md). Image, video/audio, PDF, and
presentation viewers live in [Media viewers](media-viewers.md). Link sharing,
access roles, saving, exporting, and `Open with` handoff live in
[Sharing](sharing.md).

## Artifact catalog

Both Android and iOS surface artifact search inside the `Artifacts` category of
[Workspace search](workspace-search.md) using the shared search bar (placeholder
`Search`), opening matched items in the native artifact preview.

### Platform differences (Artifact catalog)

- **Android:**
  - Hosts a full browsable blank-query artifact catalog inside Workspace Search
    `Artifacts` using
    [segmented directory rows](../shared/components.md#tool-directories-and-actions)
    and the
    [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
    Exposes `All`, `Favorites`, `Files`, `Websites`, `Images`, and
    `Presentations` in the trailing `list-filter`
    [secondary-filter menu](../shared/components.md#search-bars-and-filters).
  - **Live updates** apply to the directory for any chat and to Conversation
    Resources for the open chat. On artifact changes or reconnection, keep the
    search text, filter, and loaded rows in place. Let the current load finish,
    then refresh once for changes that arrived during it, including any newly
    loaded rows. With confirmed results, show a refresh failure only if the
    final check fails. If loading more fails, keep the tail notice through the
    queued refresh unless the next page changes or the list ends. Stop that
    refresh at the failed page even if fewer favorites match the search.
  - **Artifact type icons:** Document `file-text`, Website `globe`,
    Presentation `presentation`, Video `video`, Audio `file-audio`, Archive
    `file-archive`, SQLite database `database`.
  - Group artifacts newest-first by local generation day (`Today`, `Yesterday`,
    localized month/day, year when different; omitting weekdays and empty
    groups), displaying local clock time per row. Initial loading shows a day
    heading placeholder above four segmented rows. Each row reserves the
    overflow button's layout space without exposing an action. Pagination
    appends a trailing placeholder (`2dp` segmented gap).
  - File-kind photos, videos, and PDFs returned under `All` or `Files` keep
    their file row type/icon and open in the image, video, or PDF viewer based
    on resolved media type. Audio remains reachable in `All`, search, and mixed
    message sequences.
- **iOS:**
  - The `Artifacts` filter inside Workspace Search is server-backed search only:
    when the query is empty, it displays a centered empty state headed
    `"Search artifacts"` asking for a search term rather than browsing a
    blank-query catalog. Non-empty queries list matching server results and open
    the native preview sheet (falling back to the web Artifacts page when an
    address cannot be read natively).
  - A browsable blank-query catalog, secondary type/Favorites filter menu, day
    grouping, pagination, live directory updates, and Conversation Resources
    screen are currently implemented on Android only.

## Favorites and deletion

Currently implemented on Android.

- **Directory:** Choose `Favorites` instead of a type in `Filter artifacts`.
  Keep the search keyword and group by local time added to Favorites, newest
  first. Show `No favorites yet` for an empty collection. Use the same
  [catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
  and paging as the other filters. Skip unavailable items when browsing
  previews. An `Unavailable` favorite hides its previous name and image and
  offers only `Remove from favorites`. When any page confirms lost access,
  including during continuous preview browsing, clear the previous metadata and
  content across views immediately, even if a later page fails to load. While
  the input method composes a search, keep the displayed order but remove
  withdrawn results from All and Artifacts immediately. In Favorites, show only
  the unavailable row where the saved relation remains.
- **Chat previews:** Keep the server-confirmed artifact ID with each retained
  preview, including links opened by readers who cannot manage sharing. On
  deletion or loss of access, clear all previews confirmed to reference that
  artifact. Keep unrelated previews and their reading positions. A late lookup
  for an evicted preview cannot identify a new visit to the same URL. The ID
  alone grants no access, export, or management rights.
- **Saved files:** For an owner's file, use its canonical reference to check
  [export and link permissions](sharing.md#artifact-sharing-export-and-access)
  just as in the directory. A temporary preview URL alone grants neither export
  nor access management.
- **Hosted favorites:** Open a saved website or presentation with the temporary
  preview address authorized by its detail response. Keep that address out of
  [link sharing](sharing.md#artifact-sharing-export-and-access). Resolve the
  owner's current site address separately, including any custom domain.
- **Actions:** In Artifacts and
  [Chat resources](conversation.md#conversation-resources), tapping a readable
  row opens its preview. A trailing `ellipsis-vertical` button opens the
  [shared action menu](../shared/components.md#menus-panels-and-confirmation-dialogs).
  Mark favorites with a `star` on the leading tile without moving text. Append
  the same actions to the remote preview menu after link actions. Only include
  chat links with a confirmed, readable artifact identity. Local attachments,
  extracted files, and external links keep their existing actions.
- **Favorites:** Offer `Add to favorites` or `Remove from favorites` to readers
  once the current state is known. Show the change immediately across views,
  disable repeated actions while saving, and keep the open preview. On failure
  restore the last confirmed state and show `Couldn’t update favorites.` in the
  originating pane.
- **Delete:** Only confirmed owners see `Delete` last. Use the shared
  destructive confirmation dialog (`Delete artifact?`, `Cancel`, `Delete`). Name
  the target. Explain that files leave Artifacts and sharing stops while chat
  history and downloaded copies remain, a hosted site or presentation goes
  offline with all published versions, or a shared chat link expires and the
  original chat remains. Lock the dialog during `Deleting…`. On failure retain it
  with `Couldn’t delete artifact.` and allow another attempt. On confirmation
  remove the artifact across directories, search, and chat resources and close
  only its preview. Clear cached previews and sharing controls for chat links
  confirmed to reference the same artifact. Reopen the original chat file with a
  fresh access check. A saved favorite becomes unavailable until explicitly
  removed.

## Preview framing and containers

Both Android and iOS apply consistent artifact URL recognition and permission
rules across search and chat cards—recognizing canonical artifact links,
authenticated file uploads, CDN URLs, hosted/published sites, and official
template previews while rejecting unsafe path traversal and serving
published/public files without account credentials. Both recognize official
templates by complete catalog URL (opening illustration references and
cataloged images as images, official HTML embeds as published sites, and
keeping unlisted files on the same static host as ordinary links; social and
brand-guide template sets are currently in Android's catalog only), show
in-chat artifact cards (including shared collapsed-work `Deliverables (N)`
+ `View all` rails and sheets; see
[Result cards](conversation-cards.md#result-cards) and
[Run activity and turn summaries](conversation.md#run-activity-and-turn-summaries))
with immediate thumbnail-to-original image upgrades, display the open filename
as the single-line toolbar title, and offer single-tap retry on retryable load
failures.

### Platform differences (Preview framing and containers)

- **Android:**
  - **Live updates:** Recheck active previews in the foreground on realtime
    resync or changes to the source chat, including previews opened directly
    from chat or Search without a visible catalog. When the source is unknown,
    including images opened inside a document, recheck on artifact changes.
    A scheduled retry covers changes received during its wait without
    restarting the delay or the skeleton timer. If a queued refresh takes over
    a failed first load, keep the skeleton on its original schedule. Keep a
    downloaded image or PDF readable even if a check starts before the viewer
    opens the file. Preserve the preview during the check and after a temporary
    failure. Archive and SQLite listings also stay readable across checks,
    including while a child view is open. Clear the preview when access is
    revoked or the underlying file changes.
  - **Hosted websites and presentations:** Render both hosted websites and
    hosted HTML presentations live inside the same isolated full-viewport web
    viewer (see [Presentation viewer](media-viewers.md#presentation-viewer)),
    whether opened from chat links, Chat Resources, Artifacts, Search, or
    Favorites, keeping server covers on list rows and chat cards only. Place
    `Open in browser` in the toolbar, launching Android Custom Tabs with the
    authorized temporary preview link when private/workspace authorization is
    required (preserving canonical URLs for Copy/Share and public sites, and
    keeping generated hosted sites outside the
    [authenticated in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)).
  - **Container and viewport rules:**

    | Category                | Container & viewport rule                                                                                                                                                                                                                                                                                                                                  |
    | ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | Full-screen vs. panel   | Content previews open full screen on phones (`< 840dp`) and in the detail pane on wide windows (`>= 840dp`, with `maximize-2` / `minimize-2` expand/collapse). Action-confirmation flows (Mail review, Share preview) and unpreviewable ephemeral local files stay in the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs). |
    | Spatial & canvas media  | Images, videos, video avatars, PDFs, hosted websites, and hosted HTML presentations use the `64dp` media viewer toolbar with **0dp stage padding** below the bar.                                                                                                                                                                                          |
    | Linear reading content  | Markdown, plain text, CSV/TSV, JSON, code, configuration, archive listings, and SQLite database overviews center a reading column up to `768dp` (`20dp` phone / `32dp` wide horizontal insets, `16dp` top, `24dp` bottom).                                                                                                                                 |
    | Light media & fallbacks | Audio, `.pptx` presentations, and unsupported file fallbacks use the centered reading frame and shared controls.                                                                                                                                                                                                                                           |
    | System bars             | Always keep status and navigation bars visible within safe insets (no immersive hiding).                                                                                                                                                                                                                                                                   |

  - **Opening and leaving:** Every full-screen preview uses the standard `360ms`
    horizontal page slide-over push/pop and system predictive Back (see
    [Motion](../shared/motion.md#page-transitions-and-predictive-back)). Wide
    search detail selection and wide-pane expand/collapse update directly in
    place.
  - **Toolbar:** Back, then the open file's name, start-aligned in the shared
    top bar title style on one line. A long name shortens in the middle so its
    extension stays readable; the full name stays accessible. It changes when
    the page settles. While the file is unknown the bar names the list it came
    from (`Artifacts`, `Search results`, `Chat resources`). `Share file` /
    `Share image` stands in the bar. A page with nothing to share, such as a
    website or hosted slides, has `Open in browser` in that place.
  - **Reading pages have no header.** Content starts `16dp` below the bar.
  - **Menu (`ellipsis-vertical`):** Only authorized actions, and no menu when
    there are none: `Find` first whenever the active preview has ready
    searchable or filterable content
    ([Find and filter in previews](#find-and-filter-in-previews)), then
    `Copy content` or `Copy preview` for eligible text, `Details`
    ([Image details](media-viewers.md#image-viewer) for images),
    `Open in browser` when Share has the bar, `Open with`, `Save file` /
    `Save image`, `View source conversation` (which restores the exact item on
    Back), and link/access actions.
  - **Details:** The shared sheet with the filename and
    [read-only detail cards](../shared/components.md#read-only-detail-cards):
    kind, creation time, `Preview only` when restricted, and the source
    conversation (images show `Preview only` in `Image details`). Keep
    restricted `Preview only` status in `Details` / `Image details` with no
    on-canvas overlay across all preview types. Local files and archive entries
    show their kind and size. It is absent while a file is read, after a
    refusal, and for a locked entry.
  - **Page actions:** An unsupported file offers a centered `Open with` below
    the status copy when permitted, or `Open in browser` when it lives on the
    web. These are compact tonal buttons: a `14dp` corner on `TonalFill`, an ink
    `15sp` semibold label, `12dp` by `8dp` padding, the `48dp` target, and half
    opacity when disabled; never an amber label.
  - **Waiting & failure:** Hold type geometry through the `250ms` threshold on
    the neutral `state-hover` ground (`8dp` corner) with the skeleton shimmer
    crossing it (`Loading preview…` where text is shown); on terminal failure
    show the shared preview empty state: the kind's `24dp` glyph in
    `OnSurfaceVariant` on a `52dp` `state-hover` circle, `16dp` above
    `Couldn’t load preview`, `No preview is available for this file`,
    `Source unavailable`, or `You don’t have access to this artifact` in `17sp`
    medium `OnSurface` (at most `300dp` wide inside `24dp` padding), and its
    tonal actions `16dp` below. It is never red. A failed read of any kind
    offers `Try again`, except when the file was refused, deleted, or cannot be
    shown, where reading again cannot help. `Open with` stands beside it
    whenever export is allowed. Local files and archive entries offer
    `Open with` only. Keep authorized export and source actions available.
    Overlay export progress (`Saving file…` / `Preparing to share…` /
    `Preparing to open…`) and Snackbars at the bottom without shifting reading
    content.
- **iOS:**
  - **Modal sheet presentation:** Every artifact preview opens in a native modal
    navigation sheet with an inline filename title and trailing `x` close button.
    Use the system page size for documents and attachments so iPad previews
    can use the wider reading area.
  - **Direct toolbar actions (no overflow menu):** Places contextual icon
    buttons directly before the trailing `x`: `copy` (accessible label
    `Copy content`) for ready text documents, `share` (`Share or save to Files`
    or `Share website link` for hosted sites), `download` (`Download file to
    share or save`, spinning with `Downloading file` while fetching) when a
    shareable file is not yet cached locally, and `chevron-left` /
    `chevron-right` (`Previous image` / `Next image`) for multi-image galleries.
    Preview-only results open in the same viewers with no original download
    or file sharing action. Readable text keeps `Copy content`.
    `Details` and `View source conversation` are not currently shipped on iOS.
  - **Hosted websites & covers:** Hosted websites render live inside an embedded
    ephemeral web viewer (see
    [Presentation viewer](media-viewers.md#presentation-viewer)) with off-screen
    website cover snapshotting powering in-chat website cards.
  - **Metadata disclosure & copy differences:** When supplemental artifact
    metadata fails to load without blocking preview content, iOS shows a quiet
    bottom `File details unavailable` disclosure (`Some file details could not
    be loaded.` + `Refresh file details`). Shipped loading and error copy
    currently differs from Android: iOS displays `Loading result…` (and
    `Loading page…` over hosted web views), `Unable to open result` with an
    outline `Retry` button (plus `Open in browser` for hosted sites),
    `Preview unavailable` when Quick Look cannot open a file (with `Share this
    file or save it to Files to open it in another app.` only when export is
    allowed), and `You do not have permission to view this result.` on access
    refusal.

## Continuous browsing

### Platform differences (Continuous browsing)

- **Android:**
  - Opening an item locks a mixed-type browsable sequence to its originating
    list, reply, message, draft, or document order (preserving the snapshot on
    screen at tap time, deduplicating repeated links for the same artifact to
    its first position, and returning to the original opener on Back even if the
    underlying list shifted). Restore position for touch, and position plus
    focus for keyboard navigation.
  - **Count:** More than one item shows `2 / 5` in a `12sp` tabular caption
    inside a flat floating capsule (`12dp` by `4dp` padding) `8dp` above the
    bottom inset, or above video controls and the diff bar. It takes no touches,
    and feedback pills stay above it. When opened from a
    [reply gallery](conversation-content.md#inline-images-and-video), omit the
    capsule and expose the settled position to accessibility services on the
    pager. A list that can still load more shows no count because its total is
    unknown.
  - **Paging & gesture handoff:** Swipe continuously between items while letting
    zoomed images, zoomed/selecting PDFs, horizontal scroll regions (tables,
    code cards, wide math, CSV/TSV, JSON, hosted websites and presentations), and
    media scrubbers own gestures that begin while scrollable in the drag
    direction; a fresh drag started at either horizontal boundary hands off to
    page turning. Support keyboard arrows and TalkBack previous/next actions.
  - **Neighbor loading & pagination:** Prioritize the active page and prepare
    immediate neighbors from cache without auto-playing adjacent audio/video or
    unsolicited remote downloads for uncached PDFs/archives. Request additional
    directory pages seamlessly at loaded boundaries with a small floating edge
    loader (above video controls): a flat panel at the `14dp` control corner on
    the [floating control](../shared/components.md#floating-controls) fill,
    holding a `36dp` line with `16dp` side padding around a `16dp`
    `OnSurfaceVariant` spinner, and `Couldn’t load more` as one `15sp`
    `OnSurfaceVariant` line in the same panel on tail failure. Revocation or
    replacement retires restricted previews immediately while leaving valid
    neighbors browsable.
- **iOS:**
  - Continuous horizontal paging is currently **image-only**, covering
    multi-image reply galleries and multi-image uploaded message attachments
    using native snap paging paired with toolbar `chevron-left` /
    `chevron-right` buttons.
  - Shows a `2 / 5` page count indicator on multi-image uploaded attachments
    only (omitted on reply galleries). Prepares adjacent neighbor thumbnail
    covers while mounting an original reader only for the settled active image,
    and disables pager scrolling whenever the active image is zoomed.
  - Mixed-type continuous browsing across lists/replies and directory boundary
    pagination are currently implemented on Android only.

## Find and filter in previews

Unified in-preview Find and filter across documents, PDFs, tables, archives, and
databases is currently implemented on Android; on iOS, in-preview search is
currently limited to the local file search bar inside ZIP archive listings (see
[Archives](document-viewers.md#archives)).

Provide a unified in-preview Find and filter bar across remote artifact
previews, local draft and Mail attachment previews, nested archive entry
previews, and SQLite table detail overlays whenever the active page has
ready searchable or filterable content: searchable PDFs, archives, CSV/TSV and
SQLite tables with loaded rows, Markdown documents, formatted JSON,
syntax-highlighted code and configuration files, and non-empty plain text and
logs. Hide `Find` on images, audio, video, hosted presentations, websites,
SQLite database overviews and schema panels, loading states, empty tables,
errors, encrypted or unsupported files, and PDFs on devices without platform
PDF search support.

- **Entry & toolbar replacement:** Place `Find` (`search` icon) first in the
  viewer overflow menu (`ellipsis-vertical`) on standard previews, and directly
  in the SQLite table detail top bar when rows are loaded. Choosing `Find`
  replaces the `64dp` toolbar in place (`150ms` in-place fade, instant at
  reduced motion) with a docked search top bar (`Surface`, hairline
  `OutlineVariant` bottom divider, `768dp` maximum content width on wide
  windows):
  - Leading `arrow-left` `IconButton` (`Close find`) dismisses Find, clears
    highlights/filters, and restores keyboard focus to the `Find` trigger.
  - Shared Material 3 pill search input
    ([search bar](../shared/components.md#search-bars-and-filters), `Primary`
    cursor, trailing `20dp` `x` `Clear search` button when non-empty,
    placeholder `Find in preview`, `Filter files`, or `Filter rows`), updating
    results after `150ms` once IME composition commits (`0ms` on Clear).
  - Tabular `bodyMedium` `OnSurfaceVariant` counter (`current / total`,
    `current / 1,000+` when capped, `0 / 0`, or `Searching…` while a PDF scan
    has not yet reported a hit) with polite TalkBack announcements.
  - Trailing `48 × 48dp` `chevron-up` (`Previous match`) and `chevron-down`
    (`Next match`) `IconButton`s (`4dp` gap) in match-navigation modes (PDF,
    Markdown, formatted JSON, code, plain text), omitted in Archive and tabular
    filter modes.
  - **Responsive reflow:** Reserve space for the localized maximum counter
    (`1,000 / 1,000+` and `Searching…` in match-navigation modes;
    `2,000 / 2,000` in filter modes) so the bar does not reflow mid-search. Keep
    the search bar on one row whenever available width leaves at least `136dp`
    for the search input pill; otherwise wrap the counter and navigation
    controls cleanly onto a second row (including `320dp` at `200%` font scale)
    while keeping every interactive control at least `48 × 48dp`.
- **Back order & lifecycle:** Back precedence is IME → text selection → topmost
  menu or dialog → close Find → exit wide fullscreen → pop nested archive or
  table overlay → exit preview. Switching pager pages resets Find state and
  clears highlights. Opening an archive entry from a filtered archive preserves
  the parent archive's filter and restores focus on Back.
- **Type-specific behavior:**
  - _PDF:_ Search incrementally across pages, show `current / total`, highlight
    matches using white-paper-safe multiply tints
    ([color exceptions](../shared/foundations.md#color-exceptions)) preserved
    across theme switches, scroll to the active match on Previous/Next, and lock
    sequence paging while Find is active.
  - _Archives:_ Filter directory groups and files case-insensitively by name or
    relative path, hide empty groups, emphasize matched characters, show
    `No matching files` when empty, and open the exact underlying entry.
  - _CSV, TSV, & SQLite tables:_ Filter loaded rows case-insensitively while
    keeping the header row, column widths, active sort, truncation notice, and
    full-table `Copy table` intact
    ([tabular previews](document-viewers.md#tabular-data-previews)).
  - _Markdown, code, formatted JSON, & plain text:_ Match case-insensitively,
    highlight up to `1,000` matches (`SecondaryContainer` /
    `OnSecondaryContainer`, the active match in amber `PrimaryAction` with its
    ink `OnPrimaryAction` label, as a system find marks its current match,
    overriding syntax colors at `>= 4.5:1` contrast), wrap Previous/Next cycling, scroll
    horizontally and vertically to the active match, and keep any truncation
    notice visible. In Markdown, follow reading order across headings, prose,
    links, quotes, lists, table cells, and code cards (scrolling wide tables and
    code cards to reveal hits; keeping matches within a single text run
    separated by images/formulas; skipping hidden image descriptions, diagrams,
    embedded web previews, controls, and lines visible only in Full Code).

## Text-selection quoting into chat

Currently implemented on Android.

Eligible text-selectable previews—Markdown, code/configuration, formatted JSON,
plain text/logs (including truncated previews and raw-text fallbacks), CSV/TSV
tables, and PDFs—support quoting selected passages into the target
conversation's [composer draft](composer.md#quoted-passages).

- **Native selection menus only:** Never add a custom floating toolbar. On
  reading-frame previews, prioritize `Quote` immediately after `Copy` (`Copy`,
  `Quote`, `Select all`, and system actions), excluding card headers and
  truncation notices. On PDFs, append `Quote` to Android's native PDF selection
  menu. Omit `Quote` when the trimmed selection is empty.
- **Eligibility:** Show `Quote` only when the preview has both a confirmed
  server file identity and an authorized editable target chat (the enclosing
  chat for chat/Resources previews and their single-level linked document
  overlays, or the authorized source chat for catalog/search previews). Hide
  `Quote` on extracted archive entries, unsent/draft attachments, external or
  published links without server file identity, unavailable previews, linked
  overlays opened from catalog/search, New Chat, For You, active share mode, and
  uneditable drafts.
- **Draft handoff & Back:** Tapping `Quote` appends the selected text verbatim
  with its artifact filename source, clears selection, and focuses the new
  quote's note editor. Quoting from a chat or Conversation Resources returns
  directly to that chat; quoting from the Artifacts catalog or Workspace search
  navigates to the source chat so System Back returns to the preserved artifact
  preview and reading position for multi-passage quoting.

## Verification

- On Android, check that the first artifact starts at the same height before
  and after its date arrives. Verify that the menu button occupies the space
  reserved for it during loading and that pagination adds no extra heading.
- Verify shared artifact URL recognition (canonical, authenticated uploads, CDN,
  hosted sites, official templates), `Search` placeholder in Workspace Search
  `Artifacts` on both platforms, shared collapsed-work `Deliverables (N)` +
  `View all` rails and sheets, filename toolbar titles, thumbnail-to-original
  image upgrades, and single-tap retry on retryable read errors.
- On Android:
  - Verify previews in light and dark themes: code and JSON blocks and CSV/TSV
    tables on the neutral layers, preview empty states with their glyph circle,
    status banners for partial previews, hosted websites and presentations in
    the isolated full-viewport web viewer across chat and catalog entries, and
    the floating edge loader. Verify the action fill on the active Find match
    and primary commits, and the accent on text buttons. Tonal actions, sort
    arrows, the wrap toggle and diff selection stay neutral. Viewer text follows
    the shared mobile type scale (Body `17sp`, Subheadline `15sp`, Footnote
    `13sp`).
  - Check favorite status and failure recovery across lists and previews, search
    and page through favorites, and remove unavailable entries. Compare an
    owner's saved file with a viewer's preview and verify that Save and Manage
    access follow the confirmed permissions. Open a shared presentation from
    Favorites in the viewer and browser. For an owned site, verify that Copy
    link uses the confirmed custom domain. Check owner and editor menus,
    cancellation, and failure. Refresh a cached chat row during deletion and
    verify that the pending dialog and retry survive. Open a file from chat,
    delete it from the directory, then reopen the chat file. Verify its content
    is still readable for the owner and the old share link is gone. In two
    panes, delete an earlier directory row and verify that the preview keeps its
    reading position and active Find query. Check the same behavior when an
    earlier search result becomes unavailable. In a chat gallery with a repeated
    link, check that the same occurrence stays selected when another item
    disappears. Verify stable rows and reachable actions at narrow widths, large
    text, and in both themes.
  - Verify Artifact catalog date grouping, type filter, pagination, and phone
    vs. wide two-pane preview framing (`maximize-2` / `minimize-2`).
  - In both lists, check that updates during paging preserve the new rows,
    recovery is silent, and a final refresh failure shows one Snackbar.
  - While viewing an archive, let a live refresh exhaust its retries and open
    an entry. Revoke access and verify that both the entry and listing close.
  - Verify continuous browsing across mixed sequences, horizontal boundary
    gesture handoff, and focus/position return on Back.
  - Verify unified in-preview Find availability/hiding per type, toolbar
    replacement, `320dp` / `200%` two-row reflow, LIFO Back precedence, page
    reset, Markdown reading-order navigation, and PDF light/dark highlights.
  - Verify text-selection `Quote` ordering, eligibility exclusions, multi-quote
    accumulation, and Back return across chat-origin and catalog/search-origin
    previews.
- On iOS:
  - Verify Workspace Search `Artifacts` empty-query `"Search artifacts"` state
    and server search result opening into the modal preview sheet.
  - Verify inline filename title, direct toolbar icons (`Copy content`,
    `Share or save to Files` / `Download file to share or save` /
    `Share website link`, `chevron-left`/`chevron-right` for image galleries,
    trailing `x`), and preview-only files hiding download/share while
    keeping permitted reading and copy actions.
  - Verify embedded ephemeral web viewer for hosted websites, off-screen
    website cover snapshots on chat cards, `File details unavailable`
    disclosure, image-only pager with `2 / 5` count on uploaded attachments
    only, and shipped loading/error copy (`Loading result…`, `Loading page…`,
    `Unable to open result`, `Preview unavailable`, `Retry`,
    `You do not have permission to view this result.`).
