# Conversation content

This chapter specifies rich content rendering shared across conversation
replies, [Markdown document previews](document-viewers.md#markdown-documents),
and (where noted) [Personal Instructions](settings.md#personal-instructions).

## Markdown formatting

Replies use body prose (`bodyLarge`, `12` paragraph gap) with the shared mobile
Markdown scale: SemiBold (`600`) headings (`headlineMedium` H1, `titleLarge`
H2, `titleMedium` H3–H6, H6 in `OnSurfaceVariant`) with `24` above a heading
and `16` below it; SemiBold strong text; links in `link` blue (`Tertiary` on
Android) without an underline; and Geist Mono inline code at `85%` on a
`gray-200` chip with `4`-unit corners. Render user and Okou content faithfully
(including explicit JSON text), keeping quota and model status in their own UI.

- **Timestamps (`<time datetime>`):** Format valid paired `<time datetime="…">`
  tags on both Android and iOS in the app locale, device time zone, and system
  hour cycle (refreshing display, Copy, and Find on Android when locale or time
  settings change; Workspace Search matches source text; invalid or missing
  attributes show inner text).
- **Strikethrough & emphasized autolinks:** Support GFM `~~text~~` (keeping
  single `~` literal and striking through links like other text) and
  emphasized-autolink repair adjacent to non-ASCII/CJK characters while keeping
  pure-ASCII literals, escapes, code, URLs, and incomplete streaming tokens
  literal (except iOS's streaming hold on unfinished trailing `**` bold spans
  and leading-`|` table paragraphs below).
- **Task lists:** Render read-only GFM task lists (unordered, ordered, nested)
  aligned to the first text line (`20dp` `square-check` in `Primary` and
  `square` in `OnSurfaceVariant` on Android, shifting to `OnSecondaryContainer`
  under Find highlights, announcing `Completed` / `Not completed` and copying
  as `[x] ` / `[ ] `; Personal Instructions highlights markers in monospace at
  exact source offsets).
- **Blockquotes & horizontal rules:** Render blockquotes with a full-height
  RTL-aware `3`-unit `gray-300` start rule, `10`-unit gap to text (`13` start
  padding), and `OnSurfaceVariant` text (supporting nested blocks, lists,
  tables, and code; omitting orphan borders around standalone card-only quotes;
  shifting to `OnSecondaryContainer` under Find highlights on Android). Render
  thematic breaks as a hairline horizontal rule with `24` above and below while
  keeping a readable separator when copied.

### Platform differences (Markdown formatting)

- **Android:**
  - **CJK punctuation flanking:** Applies general CJK punctuation delimiter
    flanking repair matching Web (in addition to emphasized-autolink repair).
  - **Full-length inline code:** Renders every inline code span as a `gray-200`
    chip with `4dp` corners regardless of length. On each line, the background
    follows the visible pieces of code. Padding extends into available space
    while keeping surrounding prose and punctuation clear, including between
    pieces of the same span.
  - **Safe inline HTML (Android-only beyond `<time>`):** Renders
    attribute-free `<br>` as a line break in prose and table cells (including
    standalone leading `<br>`), paired `<b>`/`<strong>`, `<i>`/`<em>`,
    `<s>`/`<del>`, `<sup>`/`<sub>` (`75%` text size per
    [typography exceptions](../shared/foundations.md#registered-typography-exceptions)),
    and `<kbd>` (medium monospace), keeping unknown, unsafe, escaped, or
    malformed markup and code spans literal.
  - **Color swatches (Android-only):** After a standalone `#RRGGBB` hex token
    in prose or a single-token inline code span, appends a decorative `0.875em`
    square (`3dp` corners, `1dp` foreground-tinted border, `0.3em` gap),
    excluding link labels, image alt text, and code blocks; Copy and search use
    the hex text itself.
  - **Extended links:** Links bare `www.` domains (at least two labels after
    `www.`) over HTTPS and opens explicit `mailto:` / `<user@example.com>`
    links in the system email app (keeping bare email addresses plain text and
    links read-only in share selection/previews).
  - **LaTeX math (Android-only):** Typesets single-line inline `\(…\)` and
    display `\[…\]`, `$$…$$`, and closed `math` fences natively in replies,
    read-only Share rows, and non-suggestion quotes—leaving single-dollar
    currency, escapes, code, and links literal. Inline formulas match
    surrounding baseline, color, and font scale; display formulas center and
    scroll horizontally when wide. Keep source readable while streaming,
    malformed, or unavailable, expose LaTeX source to TalkBack/Copy/search, and
    preserve reading position when formulas resolve.
- **iOS:**
  - **Bounded inline code chips:** Renders inline code as rounded attachment
    chips up to `40` characters in prose and `17` characters inside table cells
    so long tokens never widen columns or break wrapping; longer spans and
    VoiceOver sessions fall back to plain styled monospace text.
  - **Streaming token hold:** While a reply is streaming, holds back an
    unfinished trailing `**` bold span or an unfinished leading-`|` table
    paragraph (outside links, images, and inline code) until closed or
    finalized, leaving completed blocks and code untouched (Android renders
    unfinished bold and pipe markers literally while streaming).
  - **Current scope:** General CJK punctuation delimiter flanking repair (beyond
    emphasized autolinks), safe inline HTML beyond `<time>`, hex color swatches,
    footnotes, and native LaTeX math typesetting are not currently shipped on
    iOS.

### Footnotes

Currently implemented on Android. In replies and Markdown documents, pair
`[^label]` with `[^label]: …` within the same document. Number notes by first
reference, reusing the number on subsequent mentions. Keep unmatched markers,
escaped syntax, and code literal.

- When a link label or image description contains a footnote, show its number
  immediately after the link or image. Keep the original destination and the
  note independently accessible.
- Show a raised `[1]` using the existing superscript style and native inline
  link treatment. Open just that note in the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with a `Footnote 1` title and selectable, scrollable `bodyMedium` content.
  Dismiss back to the same reading position. Show inline images and video
  posters as read-only media with the same access rules as the document. Show
  HTML examples as code in the panel. Keep actions in the document. Preserve
  the position of scrollable content, such as a wide table, when the first
  definition arrives in a streaming reply.
- After a divider, show the referenced notes as an ordered list with normal
  Markdown formatting. In lists and quotes, measure the four columns of
  continuation indentation from the enclosing content. Keep multiline formulas
  within their note, even while streaming. Moving definitions must not leave
  empty bullets, numbers, or quote borders in the body or in Copy. A list item
  or quote containing only link definitions has no readable content, including
  inside a note. Keep a reference literal if its definition has no readable
  content. Provide a `Back to reference` text action for each occurrence,
  numbering the actions for repeated references. Bring the originating link
  into view and restore focus for keyboard or D-pad users.
- Include references and notes in rendered Copy and Find. Workspace Search
  excerpts show the same reference numbers and highlight matching source text.
  A match inside a note opens the matching block in the endnotes, even when the
  definition was written inside a quote or list. Keep Share rows read-only,
  without return actions. File export retains the original source.

## Tables

Render Markdown tables inside a horizontally scrollable rounded card (`8`-unit
corners, hairline `gray-400` border, no cell dividers, `13 × 6` cell padding,
SemiBold header row on `state-selected`, alternating body rows on
`state-hover`, no header bar).

- **Width-fit algorithm (shared):** Give columns their natural width while the
  table fits the page. When the natural total exceeds the page width, keep each
  column at or above its floor—the widest of its readable minimum (`80`), its
  longest unbreakable Latin word, identifier, number, or URL (up to `160`), its
  inline image, or its artifact card, capped by the column’s natural
  width—while letting CJK/ideographic text wrap across lines. Fit the table
  within the page width by sharing remaining slack proportionally whenever
  column floors fit the page, and scroll horizontally only when the column
  floors themselves exceed the page width.
- **Android:** Applies `SecondaryContainer` Find highlights above alternating
  fills. Table cells stay selectable apart from surrounding prose. In
  interactive replies (including provisional first-send replies) and Markdown
  document previews, TalkBack offers a `Copy table` action on the table itself
  (and `Copy reply` covers it for everyone), copying tab- and line-separated
  text including headers, empty cells, and permitted image descriptions/links
  (`Table copied` on Android 12L and earlier; system confirmation on Android
  13+; `Couldn’t copy table.` on failure). Keep tables read-only in share
  selection and preview.
- **iOS:** Uses the same card styling and width-fit algorithm without a
  separate `Copy table` accessibility action; holds back an unfinished
  leading-`|` table paragraph while streaming until the table forms or streaming
  finishes, and caps inline code attachment chips inside cells at `17`
  characters so columns do not over-expand.

## Inline images and video

Render complete Markdown media nodes (`![...](...)`) in replies and Markdown
readers in authored order (including inside lists and table cells, and across
streaming/history). Keep raw syntax editable in user input, Personal
Instructions, and workflow editors.

- **Reply gallery:** Group consecutive top-level preview paragraphs containing
  only explicit images or videos and whitespace. Keep media links in the
  sentence or list with their punctuation, even for a row of numbered links.
  Prose, headings, lists, and other actions end the group. Show each source
  once per group. Images wrapped in links keep their own tile and destination.
- **Explicit layouts:** For side-by-side comparisons use the Markdown title
  `"image_grid WxH"` on each preview paragraph (wrapping at three columns on
  phones). For a picture with one explanation use
  `![Title](<url> "image_list WxH") Description` in its own paragraph, placing
  the square thumbnail at the start next to its title and plain description (a
  link or rich text in the description keeps the paragraph inline; omit space
  and `WxH` when dimensions are unknown).
- **Gallery grouping:** Compare consecutive previews at the same width and
  start a new group when the tallest preview would exceed the shortest by more
  than `10%`. Images without dimensions and video posters share a separate
  `16:9` frame up to `480` wide. Preserve original viewer order across groups.
- **Gallery layout:** Start on the first item and use the shortest preview's
  height throughout each group. Limit portraits and squares to `400` wide and
  landscapes to `480` wide; panoramas at least twice as wide as tall can use
  the available width with a minimum frame height of one eighth of width. Round
  the frame corners without a surrounding border. In a group that mixes images
  and videos, center each image and poster on the same neutral background and
  fit the entire picture without stretching or cropping. Keep that frame while
  swiping and when a poster is missing. In image-only groups, align the picture
  to the start of the frame. In those groups, fit screenshots up to `9:20` in
  full. For taller pages, show the top of a `9:20` preview and open the full
  page on tap (apply the height limit before comparing previews). Use a small preview
  while the selected image loads. A single item has no thumbnail row or extra
  space; when a second distinct item joins the group, add one horizontal
  thumbnail row below the frame. Loading, failure, and page changes keep the
  frame, row, and surrounding text in place.
- **Gallery preloading & interaction:** While the main frame is visible,
  prepare the adjacent image on each side at the same size as the selected
  preview and reuse ready images and pending transfers during swipes and
  thumbnail taps. Keep videos on their posters until selected; only the
  selected page opens the viewer. Keep the entire preview clear of navigation
  controls and omit visible page counters while keeping page positions
  accessible. Swipe the main preview or tap a thumbnail to switch pages; tap
  the main preview to open that item in the viewer (preserving original link,
  fragment, page order, and return focus; when a link repeats, open at the
  first position with the tapped label).
- **Access, loading & video tiles:** Describe media using alt text, else
  authorized filename, else `Image` or `Video`. Load thumbnails and video
  posters on viewport entry using the shared disposable media cache without
  downloading remote original video bytes while scrolling. Resolve authorized
  artifact references to their current version and media type, keeping
  confirmed thumbnails across temporary thumbnail check failures while the
  version matches and updating cleanly when a new revision replaces the file.
  Render a centered circular Play badge (`circle-play`, per
  [color exceptions](../shared/foundations.md#color-exceptions)) over video
  posters (or a playable fallback tile when no poster exists); tapping opens
  the [video viewer](media-viewers.md#video-and-audio-playback) and starts
  playback immediately.

| Status                      | Frame body, semantics, and action                                                                                                                                                                                                    |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Waiting                     | Shimmer loading ground with the centered media-kind glyph (no visible words); on Android, TalkBack announces `Loading image…` / `Loading video…` and exposes the authorized original/link action.                                    |
| Thumbnail or poster ready   | Fit the media or show the long-page crop described above. Keep the Play (or Android `GIF`) badge where applicable. Clear loading semantics and enable authorized actions.                                                            |
| Missing or failed thumbnail | Keep the frame with its centered media-kind glyph alone (no visible words; videos still open playback on tap). On Android, TalkBack announces `No thumbnail` and `View original`, `Open link`, or `Play` as the click action label.  |
| Restricted or invalid       | Keep the non-interactive frame with its centered media-kind glyph alone; hide restricted paths and metadata. On Android, TalkBack announces the public description with `Image unavailable` or `Video unavailable`.                    |

### Platform differences (Inline images and video)

- **Android:**
  - **Thumbnail strip:** `56dp` buttons with `48dp` cropped previews, `4dp`
    gaps, `8dp` below the main frame, marked with a `2dp` `Primary` border on
    the selected item. Scrolls the selected thumbnail fully into view when page
    or width changes while allowing independent scrolling between changes,
    announcing `Media thumbnails, 1 of 5` and each item's label/selection.
    Fades the row in/out over `150ms` (decelerating entry, accelerating exit;
    releasing input/accessibility focus on exit; reversing interrupted fades
    from current opacity; skipping fades and animated paging under reduced
    motion).
  - **Standard tiles & GIF badge:** Uses a `10:9` frame up to `200dp` wide
    (`200 × 180` at full width; `>= 144dp` in table cells), start-aligned with
    `12dp` peer gaps, `16dp` corners, `SurfaceContainerHigh` surface, `0.5dp`
    `OutlineVariant` hairline border, `>= 48 × 48dp` target, and `2dp`
    `OnSurface` focus/Find outline offset `3dp`. External-link badge sits `8dp`
    from top-end (`24dp` `FloatingControl` circle, `16dp` glyph). Multi-frame
    animated thumbnails
    (GIF, Animated WebP, Animated HEIF, and other OS-supported animated
    formats) stay static inline with a compact `GIF` badge `8dp` from
    bottom-start (merging `Animated image` into TalkBack state description).
    Fades newly loaded thumbnails in over `150ms` (`press` ease-out; immediate on
    cache reuse, scope change, or reduced motion). Deduplicates artifact cards
    for the same inline media node; an authorized outer link owns the tile tap.
    Cancels pending taps if another destination takes over.
  - **Covers:** Relies on server-provided preview covers for websites, slides,
    and documents.
- **iOS:**
  - **Thumbnail strip & retry:** Uses `60pt` buttons with `52pt` previews and a
    `link`-colored border on the selected thumbnail. Failed previews offer a
    long-press context menu action `Retry preview`.
  - **Local cover generation:** In addition to server previews, generates
    off-screen `1280 × 720` website snapshots and Quick Look PDF/deck cover
    thumbnails when a server cover is absent.
  - **Current scope:** Inline `GIF` badges on animated thumbnails are currently
    Android-only.

## Code and diagrams

Render fenced and indented code blocks in one unified card style (`state-hover`
fill, `8`-unit corners, `0` elevation, `>= 32` header outside horizontal scroll
with the fence language label and a `copy` button switching to `check` for
`1.5s`, `85%` Geist Mono with `1.45` line height, `12` padding, syntax
highlighting, and original indentation/line endings/LTR whitespace preserved).

- **Static HTML preview (`html-preview`):** Reserve a `96`-unit placeholder for
  open streaming fences without rendering partial HTML. Once closed and visible
  on the active screen, prepare previews lazily inside a sandboxed renderer
  (author scripts, navigation, and arbitrary network loads disallowed; forbidden
  interactive, script, frame, and media tags/attributes stripped; only embedded
  `data:` and authorized inline images render; vertical scroll stays owned by
  the conversation). Fall back immediately to an ordinary code card for regular
  `html` blocks, unclosed fences, or unavailable/failed rendering.
- **Mermaid diagrams:** Keep copyable source until the fence closes and local
  rendering succeeds. Display as a figure rather than code: a `Diagram` header
  with `workflow` glyph and copy-source action, a `4:3` aspect-fit frame
  showing a spinner until rendered with a `maximize-2` expand cue opening a
  full-screen zoomable diagram viewer, and a `Diagram source` disclosure below.

| Element         | Specification                                                                                                                                                                                                                                                  |
| --------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Code card       | Full reply width, `12` block gap, `state-hover` fill (borderless on Android; hairline border on iOS), `8` corners, `0` elevation.                                                                                                                              |
| Header          | `>= 32` height, `12` start padding, muted language label, `16` `gray-600` `copy` glyph (`48 × 32dp` slot extended to `48dp` touch target on Android) showing `check` for `1.5s` after copying, outside horizontal scroll.                                      |
| Source & footer | Geist Mono at `85%` of body with `1.45em` line height (`4`-space tabs, `12` side/bottom padding); Android 12-line truncation footer separated by `1dp` divider (`>= 48dp`, `bodySmall` count, wrapping `TextButton`).                                          |
| Syntax roles    | On Android, shared mobile syntax palette, light and dark: semibold magenta keyword, red string, blue or sand number, slate comment, green added and red deleted diff lines, `OnSurface` plain, adjusted to `>= 4.5:1` contrast. On iOS, native renderer syntax palette. |
| Diagram frame   | Full reply width at `4:3`, control radius, aspect-fit drawing with `maximize-2` glyph (`Surface` nodes and `SecondaryContainer` emphasis on Android; `state-hover` ground on iOS); `Diagram` + `workflow` header and `Diagram source` disclosure below.        |
| Full Code       | Android-only: `Surface`, `16dp` inset, small `TopAppBar` (`titleMedium`), Back + expand/collapse + `Copy code`; `250ms` skeleton (`Loading code…`) while loading.                                                                                              |

### Platform differences (Code and diagrams)

- **Android:**
  - **12-line preview & Full Code reader (Android-only):** Displays all lines
    up to 12; above 12 lines shows the first 12 plus a live-updating footer
    (`Showing 12 / N lines` and `View full code`, including unclosed fences on
    stop/interruption). `Copy code` copies complete current source (`Code
    copied` on Android 12L and earlier; `Couldn’t copy code.` on failure).
    Excludes language headers and truncation footers from outer selection,
    Copy, and Quote while keeping code selectable. Full Code reader opens full
    screen on phone/compact height and in the detail pane on wide screens (with
    expand/collapse to full window), scrolls on both axes with native
    selection, follows streamed lines only when at the end without selection,
    and restores horizontal scroll and action focus on Back.
  - **HTML preview images:** If authorized images together exceed the preview
    limit, show the original code card. Count each occurrence, including
    repeated images and images inside SVGs.
  - **HTML preview text extraction (Android-only):** Copy reply and Find
    messages extract default body text in reading order even before the preview
    is on screen, omitting markup, attributes, scripts, styles, hidden content,
    titles, input suggestions, unopened popovers, and closed dialogs (closed
    `<details>` contributes only its visible first `<summary>`). Reads SVG
    labels in chart position including local `<use>` references (resolving
    first matching ID, inheriting visibility, ignoring metadata/masks/clip
    paths/unused defs/cycles, bounding repeats to source size); applies inline
    and unconditional `display`/`visibility` CSS rules respecting `!important`,
    specificity, declaration order, inherited visibility, and `display:
    contents`; separates block/flex/grid items while keeping inline labels,
    amounts, and units together; ignores media queries, imports, unsupported
    selectors, and generated content; streaming placeholders and image-only
    previews contribute no text; regular HTML, disabled previews, interrupted
    fences, and rejected docs keep code; WebView/image failures leave extracted
    text unchanged. Holds reserved/cached heights during drags/flings to avoid
    layout jumps and honors explicit HTML colors over transparent corners.
  - **Mermaid error notice & PNG export:** Supports flowcharts, sequence,
    state, class, ER, XY, pie, Gantt, mindmap, and timeline diagrams with
    theme-aware `>= 3:1` lines and `>= 4.5:1` labels, keeping open `Diagram
    source` open across focus/selection/scroll. Zoomable viewer re-renders
    cleanly for zoom and offers PNG `Share image` / `Save image` export
    (deferring high-res redraw until interactive after Back previews). Invalid,
    unsupported, or oversized diagrams keep copyable source with `Couldn’t
    render this diagram`. Excludes Mermaid headers, `Diagram source` controls,
    and unavailable notices from outer selection, Copy, and Quote while keeping
    expanded/fallback source selectable.
- **iOS:**
  - **Full inline code blocks:** Renders fenced code blocks in full with
    horizontal scrolling and a hairline border (no 12-line truncation or
    separate Full Code reader).
  - **Mermaid silent fallback & viewer controls:** On render failure, silently
    falls back to the original code block without an error banner. The
    full-screen diagram viewer provides pinch/double-tap zoom, toolbar
    `zoom-out` / `zoom-in` buttons, and `Copy diagram source` without PNG
    export.

## Verification

- Verify shared Markdown rendering across Android and iOS in light and dark:
  headings (`24` above / `16` below), blue links without underline, blockquotes,
  hairline horizontal rules, GFM strikethrough, task lists, emphasized-autolink
  repair, `<time datetime>` locale/timezone formatting, table visual style
  and width-fit algorithm (`80` floor / `160` word cap, proportional slack
  before horizontal scroll), inline media galleries (`10%` height grouping,
  `image_grid`/`image_list`, `16:9` unsized/video frames, `400`/`480`/panorama/
  `9:20` caps, thumbnail strip, video Play launch, stable framing when switching
  between images and video posters of equal or different sizes), fenced code blocks,
  sandboxed `html-preview` (`96` streaming placeholder and code fallback), and
  Mermaid diagrams (`Diagram` header, `4:3` frame, zoomable viewer, `Diagram
  source` disclosure).
- On Android:
  - Verify that inline code mixing Latin and Hebrew or Arabic keeps its
    background across line breaks in both paragraph directions. Check that
    nearby prose stays outside the chip and links remain tappable.
  - Verify CJK punctuation delimiter flanking repair, footnotes (repeated
    references, long formatted notes, dismissal,
    return to exact occurrence, narrow screens, dark mode, large type, keyboard
    navigation, read-only Share), safe inline HTML beyond `<time>`, hex color
    swatches, and inline/display LaTeX across light/dark, RTL, Find highlights,
    Copy, and `200%` font scale.
  - Verify table `Copy table` TalkBack action, `GIF` badges on animated inline
    media, `144dp` minimum inline images in scrollable table cells, gallery
    `150ms` strip fades, adjacent preloading sharpness during swipes, and
    individual tiles with galleries disabled.
  - Verify 12-line code truncation, Full Code expand/collapse and Back focus,
    Mermaid `Couldn’t render this diagram` fallback and PNG `Share image` /
    `Save image` export, and `html-preview` default text extraction for Copy
    reply and Find (no CSS names or hidden labels, default breakpoint wording
    after resize, separate words for flex/grid items).
  - Verify that repeated images in HTML previews keep their sizes, labels,
    colors, layout and reading position when scrolling away and back. Oversized
    previews show source without a partial image set.
- On iOS:
  - Verify inline code attachment chips (`<= 40` chars in prose, `<= 17` chars
    in tables, plain monospace fallback for longer spans and under VoiceOver),
    bordered code blocks without 12-line truncation, `60pt` / `52pt` gallery
    thumbnail strip with `link`-colored selection border and long-press
    `Retry preview`, silent code-block fallback on failed Mermaid render,
    diagram viewer `zoom-out` / `zoom-in` / `copy` toolbar, and local
    `1280 × 720` website snapshot / Quick Look PDF & deck covers.
