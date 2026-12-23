# Conversation content

This chapter specifies rich content rendering shared across conversation
replies, [Markdown document previews](artifacts-and-viewers.md#markdown-documents),
and (where noted) [Personal Instructions](settings.md#personal-instructions).

## Markdown formatting

Replies use `bodyLarge` (`12dp` paragraph gap) and follow iOS
`OkouMarkdownStyle`: SemiBold (`600`) headings in `headlineMedium` (H1),
`titleLarge` (H2) and `titleMedium` (H3–H6, H6 in `OnSurfaceVariant`), `24dp`
above a heading and `16dp` below it; SemiBold strong text; links in the `link`
blue (`Tertiary`) without an underline. Inline code is `Monospace` at `85%` on a
gray-200 chip with `4dp` corners. Render user and Okou content faithfully
(including explicit JSON text), keeping quota and model status in their own UI.

- **Safe inline HTML:** Render attribute-free `<br>` as a line break in prose
  and table cells (including standalone leading `<br>`), and paired
  `<b>`/`<strong>`, `<i>`/`<em>`, `<s>`/`<del>`, `<sup>`/`<sub>` (`75%` text
  size per [typography exceptions](../shared/foundations.md#registered-typography-exceptions)),
  and `<kbd>` (medium monospace). Keep unknown, unsafe, escaped, or malformed
  markup and code spans literal.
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
  with `20dp` `check_box` (`Primary`, ink) and `check_box_outline_blank`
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

## Tables

Render Markdown tables inside a horizontally scrollable rounded card as iOS
`OkouMarkdownTableStyle` does (`8dp` corners, hairline gray-400 border, no cell
dividers, `bodyLarge` cells, `13 × 6dp` padding, SemiBold header row on the
selected state layer, every second body row on the hover state layer, Find
`SecondaryContainer` highlight above alternating fills). Give columns their
natural width while the table fits the page. A wider table shares up to `1.5`
page widths between its columns and never narrows one below its longest word
(up to `160dp`), its inline image or its artifact card.

A table has no header bar. In interactive replies (including provisional
first-send replies) TalkBack offers `Copy table` on the table itself, and
`Copy reply` covers it for everyone.
The copy is tab- and line-separated text including headers, empty cells, and
permitted image descriptions/links (`Table copied` on Android 12L and earlier;
system confirmation on Android 13+; `Couldn’t copy table.` on failure). Keep
tables read-only in share selection and preview.

## Inline images and video

Render complete Markdown media nodes (`![...](...)`) in replies and Markdown
readers on their own row in authored order (including inside lists and table
cells, and across streaming/history). Keep raw syntax editable in user input,
Personal Instructions, and workflow editors.

- **Access & loading:** Describe media using alt text, else authorized
  filename, else `Image` or `Video`. Load thumbnails and video posters on
  viewport entry using the shared disposable media cache without downloading
  remote original video bytes while scrolling. Resolve authorized artifact
  references to their current version and media type; keep confirmed thumbnails
  across temporary thumbnail check failures while the original version matches,
  and update cleanly when a new revision replaces the file. Cancel pending taps
  if another destination takes over before the viewer opens.
- **Video playback tiles:** Render a centered circular Play badge
  ([color exceptions](../shared/foundations.md#color-exceptions)) over video
  posters (or a playable fallback tile with `videocam` / `Play` when no poster
  exists). Tapping opens the
  [video viewer](artifacts-and-viewers.md#video-and-audio-playback) and starts
  playback immediately for that opened video.
- **States:**

| Status                      | Frame body and action                                                                                                                                                      |
| --------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Waiting                     | Static icon, description, and `Loading image…` / `Loading video…`; offer original action only when authorized.                                                             |
| Thumbnail or poster ready   | Fit full media aspect ratio (with Play badge for video or `GIF` badge for OS-supported animated images); clear loading semantics; actionable when authorized, else static. |
| Missing or failed thumbnail | Images: keep frame, description, `No thumbnail`, and `View original` or `Open link`. Videos: playable fallback tile with description and `Play`.                           |
| Restricted or invalid       | Keep public description with `Image unavailable` or `Video unavailable`; hide restricted paths and metadata.                                                               |

- **Frame geometry & motion:** `10:9` frame up to `240dp` wide (at least
  `144dp` inside table cells), aligned to parent start with `12dp` peer gaps,
  `12dp` corners, `SurfaceContainerHigh` surface, `1dp` `OutlineVariant`
  border, `>= 48 × 48dp` target, and `2dp` `OnSurface` focus/Find outline
  offset `2dp`. Compact placeholder layout below `10em` width (`8dp` padding,
  one line description, short `Loading` / `No thumbnail` / `Image unavailable`,
  no icon; below `6em` prioritize status and action). External-link badge sits
  `8dp` from top-end (`24dp` `FloatingControl` circle, `16dp` glyph). Multi-frame animated image
  thumbnails (GIF, Animated WebP, Animated HEIF, and any other OS-supported
  animated format) stay static inline and place the compact `GIF` badge (per
  [color exceptions](../shared/foundations.md#color-exceptions)) `8dp` from
  bottom-start, fading in with the thumbnail and merging localized
  `Animated image` into the tile's TalkBack state description without
  duplicating the badge text (omitted on static single-frame images). Fade newly
  loaded
  thumbnails in over `150ms` decelerating (immediate on cache reuse, scope
  change, or reduced motion). Deduplicate artifact cards for the same inline
  media node; an authorized outer link owns the tile tap.

## Code and diagrams

Render fenced and indented code blocks in one unified card style (the fence's
language as its label, none without one, original indentation/line endings/LTR whitespace preserved,
syntax-highlighted across common languages at `>= 4.5:1` contrast).

- **12-line preview & Full Code:** Display all lines up to 12; above 12 lines,
  show the first 12 plus a footer (`Showing 12 / N lines` and `View full code`)
  updating live as lines stream (including unclosed fences on stop/interruption).
  `Copy code` copies the complete current source (`Code copied` on Android 12L
  and earlier; `Couldn’t copy code.` on failure).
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
  with `Couldn’t render this diagram`.

| Element           | Specification                                                                                                                                                                                                                                             |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Code card         | Full reply width, `12dp` block gap, hover state layer fill, hairline `OutlineVariant`, `8dp` corners, `0dp` elevation (iOS `OkouCodeBlockStyle`).                                                                                                         |
| Header            | `>= 32dp` height, `12dp` start padding, `labelMedium` Medium label in `OnSurfaceVariant`, `16dp` gray-600 `Copy code` glyph in a `48 × 32dp` slot (touch area extended to `48dp`) that shows a check for `1.5s` after copying, outside horizontal scroll. |
| Source & footer   | `Monospace` at `85%` of `bodyLarge` with `1.45em` line height (`4`-space tabs, `12dp` side/bottom padding); footer separated by `1dp` divider (`>= 48dp`, `bodySmall` count, `TextButton` wrapping on narrow widths).                                     |
| Syntax roles      | iOS code colours (Textual's default theme), light and dark: semibold magenta keyword, red string, blue or sand number, slate comment, green added and red deleted diff lines, `OnSurface` plain. A colour moves toward `OnSurface` only as far as `>= 4.5:1` needs. |
| Diagram frame     | Full reply width at `4:3`, control radius, hairline border, aspect-fit drawing with an expand glyph; caption and disclosure rows are `>= 48dp` targets (`Surface` nodes, `SecondaryContainer` emphasis).                                                  |
| Full Code         | `Surface`, `16dp` inset, small `TopAppBar` (`titleLarge`), Back + expand/collapse + `Copy code`; `250ms` static skeleton (`Loading code…`) while loading.                                                                                                 |

## Verification

- Verify GFM strikethrough, task lists, CJK flanking, blockquotes, `<br>`/safe
  inline HTML, locale-updating `<time>`, hex color swatches, and inline/display
  LaTeX across light/dark, RTL, Find highlights, Copy, and `200%` font scale.
- Verify table column sizing, horizontal scroll, Copy table, inline image/video
  loading/unavailable states, and instant Play launch into the video viewer.
- Compare headings, quotes, rules, tables, inline code chips and code block
  headers with iOS side by side in light and dark.
- Verify 12-line code truncation, Full Code expand/collapse and Back focus,
  Mermaid rendering/PNG export/error fallback, and `html-preview` lazy loading
  with immediate code fallback when disabled.
