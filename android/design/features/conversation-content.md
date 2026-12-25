# Conversation content

This chapter specifies rich content rendering shared across conversation
replies, [Markdown document previews](document-viewers.md#markdown-documents),
and (where noted) [Personal Instructions](../../../mobile/design/features/settings.md#personal-instructions).

## Markdown formatting

Replies use `bodyLarge` (`12dp` paragraph gap) with the shared mobile Markdown
scale: SemiBold (`600`) headings in `headlineMedium` (H1),
`titleLarge` (H2) and `titleMedium` (H3–H6, H6 in `OnSurfaceVariant`), `24dp`
above a heading and `16dp` below it; SemiBold strong text; links in the `link`
blue (`Tertiary`) without an underline. Inline code is `Monospace` at `85%` on a
gray-200 chip with `4dp` corners. Render user and Okou content faithfully
(including explicit JSON text), keeping quota and model status in their own UI.

- **Safe inline HTML:** Render attribute-free `<br>` as a line break in prose
  and table cells (including standalone leading `<br>`), and paired
  `<b>`/`<strong>`, `<i>`/`<em>`, `<s>`/`<del>`, `<sup>`/`<sub>` (`75%` text
  size per [typography
  exceptions](../../../mobile/design/shared/foundations.md#registered-typography-exceptions)), and
  `<kbd>` (medium monospace). Keep unknown, unsafe, escaped, or malformed markup
  and code spans literal.
- **Timestamps:** Format valid paired `<time datetime="…">` tags in the app
  locale, device time zone, and system hour cycle, refreshing display, Copy,
  and Find when locale or time settings change (Workspace Search matches source
  text; invalid/missing attributes show inner text).
- **Color swatches:** After a standalone `#RRGGBB` hex token in prose or a
  single-token inline code span, append a decorative `0.875em` square (`3dp`
  corners, `1dp` foreground-tinted border, `0.3em` gap)—excluding link labels,
  image alt text, and code blocks. Keep swatches legible in light/dark themes
  and highlights; Copy and search use the hex text itself.
- **Extended links:** Link bare `www.` domains (at least two labels after
  `www.`) over HTTPS, and open explicit `mailto:` / `<user@example.com>` links
  in the system email app (keeping bare email addresses plain text and links
  read-only in share selection/previews).
- **Strikethrough & CJK flanking:** Support GFM `~~text~~` (keeping single `~`
  literal and striking through links like other text). Support CJK punctuation
  flanking for emphasis (`*`/`**`/`***`) and strikethrough (`~~`) matching Web
  while keeping pure-ASCII literals, escapes, code, URLs, and incomplete
  streaming tokens literal.
- **Task lists:** Render read-only GFM task lists (unordered, ordered, nested)
  with `20dp` `square-check` (`Primary`, ink) and `square`
  (`OnSurfaceVariant`; `OnSecondaryContainer` under Find highlights) aligned to
  the first text line, announcing `Completed` / `Not completed` and copying as
  `[x] ` / `[ ] `. Personal Instructions highlights markers in monospace at
  exact source offsets.
- **Blockquotes & horizontal rules:** Render blockquotes with a full-height
  RTL-aware `3dp` gray-300 start rule, `10dp` gap to the text (`13dp` start
  padding), and
  `OnSurfaceVariant` text (supporting nested blocks, lists, tables, and code;
  omitting orphan borders around standalone card-only quotes; shifting to
  `OnSecondaryContainer` under Find highlights). Render thematic breaks as a
  hairline `HorizontalDivider` with `24dp` above and below, while keeping a
  readable separator when copied.
- **LaTeX math:** Typeset single-line inline `\(…\)` and display `\[…\]`,
  `$$…$$`, and closed `math` fences natively in replies, read-only Share rows,
  and non-suggestion quotes—leaving single-dollar currency, escapes, code, and
  links literal. Inline formulas match surrounding baseline, color, and font
  scale; display formulas center and scroll horizontally when wide. Keep source
  readable while streaming, malformed, or unavailable, expose LaTeX source to
  TalkBack/Copy/search, and preserve reading position when formulas resolve.

### Footnotes

In replies and Markdown documents, pair `[^label]` with `[^label]: …` within
the same document. Number notes by first reference, reusing the number on
subsequent mentions. Keep unmatched markers, escaped syntax and code literal.

- When a link label or image description contains a footnote, show its
  number immediately after the link or image. Keep the original destination
  and the note independently accessible.
- Show a raised `[1]` using the existing superscript style and native inline
  link treatment. Open just that note in the [shared adaptive
  panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) with a
  `Footnote 1` title and selectable, scrollable `bodyMedium` content. Dismiss
  back to the same reading position. Show inline images and video posters as
  read-only media with the same access rules as the document. Show HTML examples
  as code in the panel. Keep actions in the document. Preserve the position of
  scrollable content, such as a wide table, when the first definition arrives in
  a streaming reply.
- After a divider, show the referenced notes as an ordered list with normal
  Markdown formatting. In lists and quotes, measure the four columns of
  continuation indentation from the enclosing content. Keep multiline
  formulas within their note, even while streaming. Moving definitions must
  not leave empty bullets, numbers or quote borders in the body or in Copy.
  A list item or quote containing only link definitions has no readable
  content, including inside a note. Keep a reference literal if its definition
  has no readable content. Provide a `Back to reference`
  text action for each occurrence, numbering the actions for repeated
  references. Bring the originating link into view and restore focus for
  keyboard or D-pad users.
- Include references and notes in rendered Copy and Find. Workspace Search
  excerpts show the same reference numbers and highlight matching source
  text. A match inside a note opens the matching block in the endnotes,
  even when the definition was written inside a quote or list. Keep Share
  rows read-only, without return actions. File export retains the original source.

## Tables

Render Markdown tables inside a horizontally scrollable rounded card (`8dp`
corners, hairline gray-400 border, no cell
dividers, `bodyLarge` cells, `13 × 6dp` padding, SemiBold header row on the
selected state layer, every second body row on the hover state layer, Find
`SecondaryContainer` highlight above alternating fills). Give columns their
natural width while the table fits the page. When the natural total exceeds the
page width, keep each column at or above its floor—the widest of its readable
minimum (`80dp`), its longest unbreakable Latin word, identifier, number, or URL
(up to `160dp`), its inline image, or its artifact card, capped by the column’s
natural width—while letting CJK/ideographic text wrap across lines. Fit the
table within the page width by sharing remaining space proportionally whenever
column floors fit the page, and scroll horizontally only when the column floors
themselves exceed the page width.

A table has no header bar. In interactive replies (including provisional
first-send replies) and Markdown document previews TalkBack offers `Copy table`
on the table itself, and `Copy reply` covers it for everyone. Table cells stay
selectable apart from the text around them.
The copy is tab- and line-separated text including headers, empty cells, and
permitted image descriptions/links (`Table copied` on Android 12L and earlier;
system confirmation on Android 13+; `Couldn’t copy table.` on failure). Keep
tables read-only in share selection and preview.

## Inline images and video

Render complete Markdown media nodes (`![...](...)`) in replies and Markdown
readers in authored order (including inside lists and table cells, and
across streaming/history). Keep raw syntax editable in user input,
Personal Instructions, and workflow editors.

- **Reply gallery.** Group consecutive top-level preview paragraphs containing
  only explicit images or videos and whitespace. Keep media links in the
  sentence or list with their punctuation, even for a row of numbered links.
  Prose, headings, lists and other actions end the group. Show each source
  once per group. Images wrapped in links keep their own tile and destination.
- **Explicit layouts.** For side-by-side comparisons use the Markdown title
  `"image_grid WxH"` on each preview paragraph. Wrap at three columns on phones.
  For a picture with one explanation use `![Title](<url> "image_list WxH") Description`
  in its own paragraph. Place the square thumbnail at the start, next to its
  title and plain description. A link or rich text in the description keeps
  the paragraph inline. Omit the space and `WxH` when dimensions are unknown.
  Other readers can use standard Markdown without a new message format.
- **Gallery grouping.** Compare consecutive previews at the same width. Start
  a new group when the tallest preview would exceed the shortest by more than
  10%. Images without dimensions and video posters share a separate 16:9
  frame up to `480dp` wide. Preserve the original viewer order across groups.
- **Gallery layout.** Start on the first item and use the shortest preview's
  height throughout each group. Limit portraits and squares to `400dp` wide
  and landscapes to `480dp`. Panoramas at least twice as wide as tall can use
  the available width, with a minimum frame height of one eighth of its width.
  Align the picture to the start of the frame and round the picture corners
  without a surrounding border. Fit phone screenshots up to `9:20` in full.
  For taller pages, show the top of a `9:20` preview and open the full page
  on tap. Apply these height limits before comparing previews.
  Use a small preview while the selected image loads. A single item has no
  thumbnail row or extra space. When a second distinct item joins the group,
  add one `56dp` row `8dp` below the frame. Loading, failure and page changes
  keep the frame, row and surrounding text in place.
- **Gallery preloading.** While the main frame is visible, prepare the adjacent
  image on each side at the same size as the selected preview. Reuse ready
  images and pending transfers during swipes and thumbnail taps. Keep videos
  on their posters until selected. Only the selected page can open the viewer.
- **Gallery interaction.** For multiple items, swipe the main preview or tap
  a thumbnail. Keep the horizontal thumbnail row visible across the full frame
  width. Use a `2dp` Primary border to mark the selected item. Keep the entire
  preview clear of navigation controls and omit visible page counters.
  Use `56dp` buttons with `48dp` cropped previews and `4dp` gaps. Scroll the
  selected thumbnail fully into view when the page or available width changes.
  Let people scroll the row independently between those changes. Announce the
  row as `Media thumbnails, 1 of 5` and each item's label and selection.
  Fade the row in when a second item arrives and out when one remains, over
  `150ms` each with decelerating entry and accelerating exit. Release input and
  accessibility focus when exit starts. Reverse interrupted fades from the
  current opacity. Skip fades and animated paging under reduced motion.
  Tap the main preview to open that item in the viewer. Keep the viewer's
  page position accessible without displaying a counter. Preserve the original
  link (including its fragment), page order and return focus. When a link
  repeats, open it at the first position with the tapped label.
- **Access & loading:** Describe media using alt text, else authorized
  filename, else `Image` or `Video`. Load thumbnails and video posters on
  viewport entry using the shared disposable media cache without downloading
  remote original video bytes while scrolling. Resolve authorized artifact
  references to their current version and media type; keep confirmed thumbnails
  across temporary thumbnail check failures while the original version matches,
  and update cleanly when a new revision replaces the file. Cancel pending taps
  if another destination takes over before the viewer opens.
- **Video playback tiles:** Render a centered circular Play badge
  ([color exceptions](../../../mobile/design/shared/foundations.md#color-exceptions)) over video
  posters (or a playable fallback tile with `videocam` / `Play` when no poster
  exists). Tapping opens the
  [video viewer](media-viewers.md#video-and-audio-playback) and starts
  playback immediately for that opened video.
- **States:**

| Status                      | Frame body and action                                                                                                                                                      |
| --------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Waiting                     | Static icon, description, and `Loading image…` / `Loading video…`; offer original action only when authorized.                                                             |
| Thumbnail or poster ready   | Fit the media or show the long-page crop described above. Keep the Play or `GIF` badge where applicable. Clear loading semantics and enable authorized actions.            |
| Missing or failed thumbnail | Images: keep frame, description, `No thumbnail`, and `View original` or `Open link`. Videos: playable fallback tile with description and `Play`.                           |
| Restricted or invalid       | Keep public description with `Image unavailable` or `Video unavailable`; hide restricted paths and metadata.                                                               |

- **Standard tile geometry and motion.** Use a `10:9` frame up to `240dp` wide (at least `144dp`
  inside table cells), aligned to parent start with `12dp` peer gaps, `12dp`
  corners, `SurfaceContainerHigh` surface, `1dp` `OutlineVariant` border,
  `>= 48 × 48dp` target, and `2dp` `OnSurface` focus/Find outline offset `2dp`.
  Compact placeholder layout below `10em` width (`8dp` padding, one line
  description, short `Loading` / `No thumbnail` / `Image unavailable`, no icon;
  below `6em` prioritize status and action). External-link badge sits `8dp` from
  top-end (`24dp` `FloatingControl` circle, `16dp` glyph). Multi-frame animated
  image thumbnails (GIF, Animated WebP, Animated HEIF, and any other
  OS-supported animated format) stay static inline and place the compact `GIF`
  badge (per [color exceptions](../../../mobile/design/shared/foundations.md#color-exceptions))
  `8dp` from bottom-start, fading in with the thumbnail and merging localized
  `Animated image` into the tile's TalkBack state description without
  duplicating the badge text (omitted on static single-frame images). Fade newly
  loaded thumbnails in over `150ms` decelerating (immediate on cache reuse,
  scope change, or reduced motion). Deduplicate artifact cards for the same
  inline media node; an authorized outer link owns the tile tap.

## Code and diagrams

Render fenced and indented code blocks in one unified card style (the fence's
language as its label, none without one, original indentation/line endings/LTR
whitespace preserved, syntax-highlighted across common languages at `>= 4.5:1`
contrast).

- **12-line preview & Full Code:** Display all lines up to 12; above 12 lines,
  show the first 12 plus a footer (`Showing 12 / N lines` and `View full code`)
  updating live as lines stream (including unclosed fences on stop/interruption).
  `Copy code` copies the complete current source (`Code copied` on Android 12L
  and earlier; `Couldn’t copy code.` on failure). Keep card headers (language
  labels) and 12-line truncation footers outside outer text selection, Copy, and
  Quote while keeping code source selectable.
- **Full Code reader:** Opens full screen on phone/compact height and inside
  the detail pane on wide screens (with expand/collapse to full window).
  Scrolls independently on both axes with native selection, following streamed
  lines only when at the end without selection. Back restores the source card's
  horizontal scroll and action focus.
- **Static HTML preview (`html-preview`):** When HTML preview is enabled for
  the workspace, reserve a `96dp` `SurfaceContainerHigh` placeholder for open
  streaming fences without rendering partial HTML. Once closed and visible on
  the active screen, prepare previews lazily so scrolling stays smooth (keeping
  native transcript rendered first, avoiding layout jumps during drags/flings
  by holding reserved/cached heights until scrolling settles, and honoring
  explicit HTML colors over transparent corners). Vertical scroll stays owned
  by the conversation; author scripts, navigation, and arbitrary network loads
  are disallowed (only embedded and authorized inline images render). Fall back
  immediately to ordinary code cards for regular `html` blocks, unclosed
  fences, disabled previews, or unavailable/failed rendering.
- **Preview text:** Copy reply and Find messages use the same default body
  text in reading order, even before a preview has been on screen. Omit
  markup, attributes, scripts, style rules and hidden content. Skip titles,
  input suggestions, unopened popovers and closed dialogs. Closed details
  contribute only their first summary, and only when that summary is visible.
  - Read SVG labels at their position in the chart, including local `use`
    references to text, groups and symbols. A visible reference can use
    a label from a hidden chart. Resolve the first matching ID in the
    document and inherit visibility at the point of use. Ignore metadata,
    masks, clipping paths, unused definitions and cycles. Limit repeats to the
    size of the preview source so later distinct labels and prose are kept.
  - Apply common `display` and `visibility` values from inline styles and
    unconditional style rules with type, class, ID, child and descendant
    selectors. Respect `!important`, specificity, declaration order and
    inherited visibility. An explicit display style can reveal a label
    hidden by the HTML `hidden` attribute. Separate block, flex and grid
    items while keeping inline labels, amounts and units together. A
    `display: contents` wrapper passes its children through to that layout.
  - Ignore media queries, imported styles, unsupported selectors and
    generated content. A label that switches at a breakpoint keeps its
    default wording for both actions, regardless of screen width.
  - Streaming placeholders and image-only previews contribute no text.
    Omit empty quote and list markers while keeping later item numbers.
    Regular HTML examples, disabled previews, interrupted fences and
    documents rejected by static filtering keep their code. Image loading
    or WebView failures leave the default text unchanged for both actions.
    Copy code always returns the original source when a code card is shown.
- **Mermaid diagrams:** Keep copyable source until the fence closes and local
  rendering succeeds (supporting flowcharts, sequence, state, class, ER, XY,
  pie, Gantt, mindmap, and timeline diagrams with theme-aware `>= 3:1` lines
  and `>= 4.5:1` labels). A diagram is a figure, not code: a `Diagram` caption
  with its copy action, a `4:3` frame that shows a spinner until the drawing is
  ready, and a `Diagram source` disclosure below (keeping open source open
  across focus/selection/scroll). Tapping the frame opens the single-image
  zoomable diagram viewer (re-rendering cleanly for zoom and PNG `Share image`
  / `Save image` export; deferring high-res redraw until interactive after Back
  previews). Invalid, unsupported, or oversized diagrams keep copyable source
  with `Couldn’t render this diagram`. Keep Mermaid card headers, `Show source`
  / `Hide source` controls, and unavailable notices outside outer text
  selection, Copy, and Quote while keeping expanded or fallback source
  selectable.

| Element         | Specification                                                                                                                                                                                                                                                       |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Code card       | Full reply width, `12dp` block gap, hover state layer fill with no line, `8dp` corners, `0dp` elevation.                                                                                                                                             |
| Header          | `>= 32dp` height, `12dp` start padding, `labelMedium` Medium label in `OnSurfaceVariant`, `16dp` gray-600 `Copy code` glyph in a `48 × 32dp` slot (touch area extended to `48dp`) that shows a check for `1.5s` after copying, outside horizontal scroll.           |
| Source & footer | `Monospace` at `85%` of `bodyLarge` with `1.45em` line height (`4`-space tabs, `12dp` side/bottom padding); footer separated by `1dp` divider (`>= 48dp`, `bodySmall` count, `TextButton` wrapping on narrow widths).                                               |
| Syntax roles    | Shared mobile syntax palette (Textual's default theme), light and dark: semibold magenta keyword, red string, blue or sand number, slate comment, green added and red deleted diff lines, `OnSurface` plain. A colour moves toward `OnSurface` only as far as `>= 4.5:1` needs. |
| Diagram frame   | Full reply width at `4:3`, control radius, hairline border, aspect-fit drawing with an expand glyph; caption and disclosure rows are `>= 48dp` targets (`Surface` nodes, `SecondaryContainer` emphasis).                                                            |
| Full Code       | `Surface`, `16dp` inset, small `TopAppBar` (`titleLarge`), Back + expand/collapse + `Copy code`; `250ms` static skeleton (`Loading code…`) while loading.                                                                                                           |

## Verification

- Verify repeated references, long formatted notes, dismissal and return to
  the correct occurrence in replies and files, including narrow screens,
  dark mode, large type, keyboard navigation and read-only Share.
- Verify GFM strikethrough, task lists, CJK flanking, blockquotes, `<br>`/safe
  inline HTML, locale-updating `<time>`, hex color swatches, and inline/display
  LaTeX across light/dark, RTL, Find highlights, Copy, and `200%` font scale.
- Verify table column sizing, horizontal scroll, Copy table, inline image/video
  loading/unavailable states, and instant Play launch into the video viewer.
- Verify headings, quotes, rules, tables, inline code chips, and code block
  headers in light and dark themes.
- Verify mixed media stay grouped and nearby text stays in place as previews
  arrive out of order for items without dimensions. For sized images, verify
  that a 10% height difference stays together and a larger difference starts
  a new group before loading. Check long-page crops, stable paging, both strip
  fades, rapid toggles, reduced motion, selection, viewer order and return
  focus. Swipe to a prepared image and tap back. Both pictures should stay
  sharp, including during the drag. Verify that page positions are accessible
  without visible counters in the gallery and its viewer. Check individual
  tiles with galleries disabled.
- Verify 12-line code truncation, Full Code expand/collapse and Back focus,
  Mermaid rendering/PNG export/error fallback, and `html-preview` lazy loading
  with immediate code fallback when disabled. Verify Copy reply preserves
  surrounding prose and Find targets the preview without matching CSS names
  or hidden labels. Check that default labels stay searchable after resizing
  and that adjacent flex or grid items copy as separate words.
