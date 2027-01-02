# Conversation content

Apply these rendering and reading rules to user messages, assistant replies, and
[Markdown previews](document-viewers.md#markdown-documents).
Keep source editable in user input, [Personal Instructions](settings.md#personal-instructions)
and workflow editors. Preserve explicit text, including JSON. Keep quota and
model status in their own controls.
For whole replies, the copy formatting below applies to Android's
[`Copy reply`](conversation.md#reply-actions).

## Structured feedback and inline references

Keep saved names literal and selectable in prose and quote notes. Follow
[Inline references](#inline-references) below for appearance, wrapping, and tap
targets. Preserve identity even for identical names or offline
computers. Reading a snapshot never starts a session, runs a workflow, or
requests access. Unavailable snapshots stay readable. Keep templates, workspace
paths, skills, and unbound lookalikes non-navigable. Return from a linked item
to the same position and draft.

- Android distinguishes `Chat` (`message-square`), `Project` (`folder`),
  `Computer` (`monitor`), `Artifact` and `File` (`file-text`), `Folder`
  (`folder-open`), `Template` (`presentation`), and `Skill` (`puzzle`). Show
  the full Project-relative path or slash name. Use muted `bodySmall`
  placeholders for unsupported content.
- Keep the submitted [template](composer-tools.md#templates) title visible
  through retries and catalog changes without exposing settings or preview
  addresses. Wrap explicit [visualization](composer-tools.md#visualization)
  labels in selection order below the message in muted `bodySmall`. Omit
  unknown or implicit choices and private instructions. Changes to the next
  draft leave the submitted message intact.

Group consecutive quotes from one source under a muted heading in the bubble.
Use a `2`-unit leading rule, `12` start padding, selectable muted excerpt, and
the user's note with references.

| Source         | Heading                                                    |
| -------------- | ---------------------------------------------------------- |
| For You        | `Suggestion` with literal title and optional rationale     |
| Forwarded chat | `Forwarded from “<title>”`                                 |
| Artifact       | `Quoted from <filename>`                                   |
| Mail           | `Quoted from an email draft` or `Quoted from a sent email` |
| Reply          | `Quoted from your reply` with count variants               |

On Android separate quotes with a `1dp` `OutlineVariant` line. Support math
outside suggestions. Use `OnSecondaryContainer` for borders, headings, and text
under Find highlights. On iOS use `Quoted from <title>` for forwarded chats,
`Feedback on email draft` or `Feedback on sent email` for mail, and `Quoted
passage` / `Quoted passages` for replies and artifacts.

### Inline references

In [composer text](composer-tools.md#at-sign-mention-suggestions) and user
messages, inline references stay inline on the surrounding paragraph baseline
without breaking selection or Find, and never trigger network calls or
navigation until tapped. In drafts on both platforms and sent messages on
Android, join the computer name and saved Chrome profile names with `" · "` in
selection order.

- **Android (composer and sent messages):** Keep the localized type and name on
  the surrounding baseline in Medium weight, using a dedicated `16/24sp`
  user-message body role (`0` tracking, distinct from `17sp` `bodyLarge`)
  throughout the message editor, send transition, and ordinary user bubble
  (including comments on quotes) so inserting or removing a reference never
  resizes the line (preserving smaller roles in compact previews). Center a
  decorative outlined symbol at `1.125×` the actual scaled local font size
  (`18dp` at default `16sp`) within the existing line. At default size leave
  about `3dp` on each side of the symbol and `6dp` on each side of the short
  `1dp` vertical rule (`32%` `Primary`) between type and name, centered in their
  respective gaps. Above `1.3×` font scale, use the natural width of the
  enlarged spaces without extra padding so short labels still fit with
  punctuation. Keep a thin space after the name in the editor and before
  following content, omitting it when the reference ends a paragraph in a sent
  message so it cannot wrap onto an empty colored line (all spacing is visual
  only). Draw a rounded accent wash behind the occupied text on each line
  (`PrimaryContainer` with `OnPrimaryContainer` for the symbol, type, and name)
  with no outer stroke—at default size a `21dp` band within the `24dp` line and
  `4dp` corners, scaling with text while keeping space between lines clear and
  drawing native text selection above it. Decorations never increase line height
  or add an accessibility stop. Move short references to a fresh line together
  when possible; start a leading reference on the first line even at `200%`;
  keep the type with the start of a longer name while letting the full name or
  path wrap; allow a break after the reference; announce type and name once; and
  keep copy, selection, and Find free of decorative marks. In a sent message or
  note, taps open addresses and available chats, projects, artifacts, and
  computers by their bound identity.
- **iOS:** Composer drafts render rounded state-layer inline pills (`6pt`
  thumbnail radius, `state-selected-hover` light / `state-selected` dark fill,
  `state-pressed` hairline, `selected-foreground` icon) sized to the surrounding
  text line height with a `1pt` vertical inset so inserting a reference never
  expands line height, showing the icon (`message-circle`, `monitor`, `folder`,
  `file`, `terminal`, or `package`) and title only (no localized type label or
  vertical rule). Show workspace files and folders by path without a leading
  `@`. In sent messages and quote notes, use Medium text on the same translucent
  state-layer fill without an icon, type label, vertical rule, or Chrome
  profiles. Prefix workspace files and computers with `@` and skills with `/`.
  Taps open `http`/`https` links, chats, and projects by their bound identity.
  Display other saved snapshots inline.

### Voice messages

Play [voice clips](composer.md#voice-clips) in document order. Load private
audio only on play, follow the [buffering delay](media-viewers.md#video-and-audio-playback)
and pause on background, departure, or recording. Keep private identifiers and
addresses hidden. Leave mixed text independently selectable.

- **Android** places full players on `CardFill` inside the bubble. Remember
  recent durations for the workspace session. Shorten the waveform before
  letting text grow the row. Show `hourglass` while buffering. On failure
  replace the disc icon with `circle-alert`, announce `Can’t play audio` with
  clip position and count for multiple recordings, and let the same control retry.
- **iOS** places one sequential player outside the bubble, full for voice
  alone and compact with files or text.

## Sent attachments

End-align files in authored order above the bubble, without fill, `8` apart.
Use [Result cards and stacks](conversation-cards.md#result-cards). Keep
[one-run Gmail files](conversation-approvals.md#one-run-gmail-attachments)
separate from ordinary uploads.

Show only the marked PNG for annotated images, including older messages. Keep
the same marked filename through summaries, previews, image details, copy,
export, sharing, loading, and retry. Never expose the original. If the marked
copy cannot be identified, show the filename alone without actions and exclude
the message from link sharing. On access loss hide staged images in both
message and viewer until access returns.

- **Android** places a `GIF` badge (`92%` `SecondaryContainer` /
  `OnSecondaryContainer`, `4`-unit corners) `8` from bottom-start on animations
  and announces `Animated image` with the image. Keep a failed standalone tile
  with a centered `refresh-cw` labelled `Try again`. The rest still opens the
  [viewer](media-viewers.md#image-viewer). Stacks remain one control. Viewing an
  image, even by swiping, restores its thumbnail on return. Keep healthy tiles
  steady. Return keyboard or D-pad focus to the retried tile or, if no longer
  actionable, its message. Touch restores position alone.
- **iOS** opens files directly in the shared viewers and Quick Look. Recover
  thumbnails through the viewer.

## Markdown formatting

Use the [mobile type scale](../shared/foundations.md#shared-mobile-type-scale)
and [shared shape rules](../shared/foundations.md#spacing-shape-and-accessibility)
for chips, tables and code cards. Use Body with `12` between paragraphs.
Give headings `24` above and `16` below,
with H6 in `OnSurfaceVariant`. Use SemiBold for strong text. Follow
[conversation links](conversation-cards.md#links-and-trusted-actions) for
link treatment, including emphasized addresses beside CJK punctuation.

| Content               | Presentation                                                                                                                                                                                                                                                             |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `<time datetime="…">` | Use the app locale, device time zone and system clock format. Keep the inner text for a missing or invalid timestamp. When settings change, refresh the displayed time. On Android, update `Copy reply` and `Find messages` to match. Workspace Search uses source text. |
| Strikethrough         | Strike `~~text~~` including links. Keep a single `~` literal.                                                                                                                                                                                                            |
| Task list             | Align read-only checks to the first line, including nested and numbered tasks. Announce `Completed` or `Not completed`, copy as `[x] ` or `[ ] ` and preserve monospaced source markers in Personal Instructions.                                                        |
| Blockquote            | Use muted text, a full-height `3`-unit `gray-300` leading rule and `10` gap. Support nested blocks. Omit empty borders around standalone cards.                                                                                                                          |
| Thematic break        | Leave `24` above and below a hairline and keep a readable separator in Copy.                                                                                                                                                                                             |
| Inline code           | Use Geist Mono at `85%` on `gray-200`. Follow visible code across wrapped lines without covering surrounding prose or punctuation.                                                                                                                                       |

On Android use `20dp` `square-check` in `Primary` or `square` in
`OnSurfaceVariant`. Use `OnSecondaryContainer` on Find highlights for checks
and quotes. Show incomplete markup literally while streaming. On iOS use
inline chips through `40` characters in prose or `17` in cells and styled
monospace for longer spans or VoiceOver. Hold unfinished trailing bold text
and leading-pipe table paragraphs until closed or finalized, leaving completed
content, links and code untouched.

### Collapsible sections

In Android chat replies, show the summary of a complete top-level
`<details>` section as a button with a leading `chevron-right`. Turn it down
when open and announce `Collapsed` or `Expanded`. Start closed unless the
opening tag has `open`. Tapping the summary toggles only its own Markdown
body. Keep the choice when scrolling away and back. Use the same inline
Markdown formatting for single-line and multiline sections. Treat tags
inside code and escaped tags as literal text. Leave incomplete or ambiguous
sections readable. Show nested groups literally, without collapse controls.
Resume normal folding at the next top-level section.

Keep emphasis, highlighting, underlining, strikethrough, superscript,
subscript, keyboard labels and inline code in the summary. Join wrapped
source lines with a space. Use one button for the entire title. Leave
sections with empty titles, mismatched tags, attributes on inline styles,
links or images in the title readable without a toggle.

[Copy reply](conversation.md#reply-actions) and
[Find messages](conversation.md#find-messages) include the summary and full
body without the wrapper tags. Workspace Search highlights the matching
words in the visible title. Selecting text covers visible content only.
Opening a search result or returning to a footnote reference inside a body
reveals that section. A match in the summary alone leaves the section as it was.

### Inline HTML, colors and math

- Render a plain `<br>` as a line break including in tables. Support paired
  `<b>` / `<strong>`, `<i>` / `<em>`, `<s>` / `<del>`, superscript `<sup>`,
  subscript `<sub>`, and footnote references (`75%` of surrounding text size
  with raised or lowered baseline),
  and Medium monospace `<kbd>`. Keep unknown, unsafe, escaped or malformed
  markup and code literal.
- In Android chat, highlight plain paired `<mark>` text with
  `TertiaryContainer` behind the original text or link color. Underline
  `<u>` and `<ins>` text, keeping any strikethrough. Apply the same styles
  in table cells. Copy and Find use the enclosed text. Keep the Find
  highlight visible around marked text.
- Follow a standalone `#RRGGBB` in prose or a single-token inline code span
  with a decorative `0.875em` square, `3` corners, a `1`-unit foreground-tinted
  edge and `0.3em` gap. Exclude link labels, alt text and code blocks.
- Typeset single-line `\(…\)` inline at the surrounding baseline, scale and
  color. Center `\[…\]`, `$$…$$` and closed `math` blocks with horizontal
  scrolling when wide. Include read-only Share and non-suggestion quotes.
  Leave currency, escaped text, code and links literal. Keep LaTeX readable
  while streaming or unavailable and preserve position when it renders.

### Footnotes

Pair `[^label]` with `[^label]: …` in the same document. Number by first
reference and reuse that number for repeats.
Leave unmatched or empty notes, escaped markers and code literal. Show a
raised linked `[1]` after a link or image when its label contains a note.
Keep both destinations independently accessible.

- Open one `Footnote 1` [panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with selectable, scrolling `bodyMedium` content. Keep media read-only under
  document permissions and HTML examples as code. Dismiss to the same position.
- List referenced notes in order after a divider with normal formatting,
  including multiline formulas. Leave no empty list markers or quote borders
  behind. Keep wide tables steady as definitions arrive. Offer `Back to
reference` for each occurrence, numbered for repeats. Restore the originating
  link and keyboard or D-pad focus. Omit return actions in read-only Share.
- Include references and endnotes in Copy and Find. Use the same numbering in
  Workspace Search. Open a matching note at the end, even if written inside a
  quote or list. Export the original source.

## Tables

Use a rounded card with a hairline `gray-400` border, `13 × 6`
cell padding and no cell dividers or header bar. Set the SemiBold header on
`state-selected` and alternate body rows on `state-hover`.

Use natural widths when they fit. Otherwise protect each column's readable
minimum (`80`), longest unbreakable word, number, identifier or URL (up to
`160`), inline image and artifact width, without exceeding its natural width.
Allow ideographs to wrap and distribute spare space proportionally. Scroll
horizontally only if those minimums exceed the page.

In Android chat, scroll a long table vertically with the reply. Keep the
same columns and horizontal position as rows enter view. Preserve the
reading position when the reply grows. Find, selection, keyboard navigation
and returning from a preview must reach cells beyond the visible rows.

On Android layer Find highlights over row fills. Offer `Copy table` in
TalkBack on interactive replies, even before first-send confirmation, and in
Markdown previews. Include headers, empty cells and permitted image descriptions
and links, separated by tabs and newlines. Use `Table copied` through Android
12L, system feedback from Android 13 and `Couldn’t copy table.` on failure.
Keep tables read-only in share selection and preview.

## Inline images and video

Render complete `![alt](url)` media in order, including lists and table cells.
Keep [artifact cards and covers](conversation-cards.md#result-cards) distinct
from embedded media. Avoid a second card for the same item. A permitted
outer link owns the tap. Otherwise retain access to the image itself.

### Reply gallery

Group consecutive top-level paragraphs containing only previews and whitespace.
Keep numbered links, inline links and punctuation in their sentence or list.
End the group at prose, headings, lists or actions. Show a source once per group,
keeping a linked image's own tile and destination.

- For comparisons use the title `"image_grid WxH"` on each preview paragraph,
  wrapping at three columns on phones. For `![Title](<url> "image_list WxH")
Description` place a square thumbnail beside the title and rich inline
  description (preserving inline code, emphasis and links). Keep paragraphs
  containing additional images inline. Omit the space and dimensions when
  unknown.
- At equal width split groups when the tallest preview exceeds the shortest
  by more than `10%`. Compare after cropping tall pages. Give unsized images
  and video posters a separate `16:9` frame up to `480` wide.
- Start on the first item at the shortest preview height. Cap portraits and
  squares at `400` wide and landscapes at `480`. Panoramas at least twice as
  wide as tall can fill the width with height at least one eighth of width.
  Round the frame without a border. In image-only groups align to the start
  and fit screenshots through `9:20`. Show the top `9:20` of taller pages and
  open in full on tap. In mixed groups center complete images and posters on
  the same neutral ground without stretching or cropping.
- Keep the frame, surrounding text and any thumbnail row steady during loading,
  failure and swiping. Use a small preview while loading. Add a single strip
  only with a second distinct item. Swipe the main frame or tap a thumbnail to
  switch. Keep controls off the preview and announce positions without visible
  counters. Tap the main frame to open the selected item in [viewer order](artifacts.md#continuous-browsing)
  across groups. Preserve the original link, fragment and return focus. For
  repeats start at the first position with the tapped label.

### Media states

Describe media with alt text, an authorized filename or `Image` / `Video`.
Prepare visible previews and neighboring images at display size. Keep videos
on posters until tapped. Use the current accessible revision and keep its
confirmed preview during temporary failures. Center a [Play badge](../shared/foundations.md#color-exceptions)
on a poster or playable fallback. Open the [viewer](media-viewers.md#video-and-audio-playback)
and play immediately.

| State                 | Frame and accessibility                                                                                                                   |
| --------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| Waiting               | Shimmer and centered kind glyph. Announce `Loading image…` or `Loading video…` and offer permitted original or link actions.              |
| Ready                 | Clear loading announcements and enable permitted actions.                                                                                 |
| Missing thumbnail     | Keep the kind glyph alone. Announce `No thumbnail` with `View original`, `Open link` or `Play` as applicable.                             |
| Restricted or invalid | Keep an inert glyph, hide private paths and metadata and announce the public description with `Image unavailable` or `Video unavailable`. |

On Android use `56dp` strip buttons with `48dp` cropped previews, `4dp` gaps,
`8dp` below the frame and a `2dp` `Primary` selection border. Bring selection
fully into view on page or width changes, allowing independent scrolling
between them. Announce `Media thumbnails, 1 of 5` and each label and selection.
Fade the strip with `press` timing and release focus on exit. Follow
[reduced motion](../shared/motion.md#continuity-and-reduced-motion) for paging.

For individual Android tiles use `10:9` up to `200dp` wide, at least `144dp`
in tables. Start-align with `12dp` gaps, `16dp` corners, `SurfaceContainerHigh`
and a `0.5dp` `OutlineVariant` edge. Offset the `2dp` focus or Find outline
by `3dp`. Inset a `24dp` external-link circle with `16dp` glyph `8dp` from
top-end. Fade newly loaded thumbnails with `press` motion, immediately showing
reused images. Keep animated thumbnails still with the [animation badge](#sent-attachments).

On iOS use `60pt` buttons with `52pt` previews, a `link` border on selection
and `Retry preview` on long press after failure.

## Code and diagrams

Use one horizontally scrolling card for fenced and indented code. Preserve
indentation, line endings and left-to-right whitespace. `Copy code` copies
the complete current source, including lines beyond a preview.

| Element      | Presentation                                                                                                                                                                                                                                                    |
| ------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Card         | Full reply width, `12` block gap, `state-hover` fill, flat and borderless on Android, hairline on iOS.                                                                                                                                                          |
| Fixed header | At least `32` tall with `12` start padding, muted language and `16` muted `copy` icon changing to `check` for the [confirmation interval](../shared/motion.md#shared-rhythmic-timings-and-clocks). Android extends the `48 × 32dp` slot to a full touch target. |
| Source       | Geist Mono at `85%`, `1.45` line height, four-space tabs and `12` side and bottom padding.                                                                                                                                                                      |
| Highlighting | On Android use SemiBold magenta keywords, red strings, blue or sand numbers, slate comments, green additions, red deletions and `OnSurface` plain text at `4.5:1` or better. On iOS use native syntax colors.                                                   |

On Android after twelve lines show a live `Showing 12 / N lines` footer with
`View full code` even after interruption. Separate it with a `1dp` divider,
allow at least `48dp` and wrap the action beside the `bodySmall` count. Use
`Code copied` through Android 12L and `Couldn’t copy code.` on failure.
On iOS show the entire block inline.

Open Full Code on `Surface` with `16dp` insets, Back, `Copy code` and a
[loading skeleton](../shared/state-and-feedback.md#skeleton-and-progress-geometry)
labelled `Loading code…`. Use full screen on phones or in compact height and
an expandable detail pane on wide screens. Support two-axis scroll and native
selection. Follow new lines only at the end without selection. Back restores
horizontal position and action focus.

### Static HTML preview

Reserve `96` units while an `html-preview` fence streams. Display only a
closed preview visible on the active screen. Keep it static and let the
conversation scroll. Allow only embedded images and authorized inline images. Block scripts,
interactive controls, navigation, frames and arbitrary network loads. Preserve
explicit colors, transparent corners and reading position through scrolling.

Show the whole code card for ordinary HTML, interrupted or rejected previews
and failed rendering. If images exceed the preview limit, including repeated
and embedded occurrences, show source without a partial image set.

### Mermaid diagrams

Keep copyable source until the fence closes and rendering succeeds. Show
`Diagram` with `workflow` and copy-source actions. Fit the drawing in a full
width `4:3` frame with rounded corners, a loading spinner and `maximize-2`
opening a zoomable full-screen viewer. Keep `Diagram source` below the figure
and preserve disclosure during focus, selection and scroll.

- **Android** supports flowchart, sequence, state, class, ER, XY, pie, Gantt,
  mindmap and timeline diagrams. Use `Surface` nodes and `SecondaryContainer`
  emphasis. Keep lines at `3:1` and labels at `4.5:1` or better. Keep zoom
  sharp and offer PNG `Share image` and `Save image`. Show `Couldn’t render
this diagram` with source for invalid, unsupported or oversized input.
- **iOS** uses a `state-hover` ground, pinch and double-tap zoom, `zoom-out`,
  `zoom-in` and `Copy diagram source`. On failure return quietly to code.

## Selection and copy

When copying or quoting a [selection](conversation.md#selection-quote-and-fork),
keep body text, independently selectable table cells, code and expanded or
fallback diagram source. Exclude language headers, truncation footers, diagram
controls and error notices. Trim whitespace and omit empty selections. Keep
color values free of decoration and expose LaTeX source to assistive reading,
Copy and search.

On Android, [Copy reply](conversation.md#reply-actions) and
[Find messages](conversation.md#find-messages) use the text visible by
default in an HTML preview, even offscreen. Follow reading order, including
chart labels in place and only the summary of a closed disclosure.
Separate blocks and keep amounts with units. Omit markup, hidden
content and controls. Loading placeholders and image-only previews contribute
no text. A rendering or image failure retains the preview text. Ordinary HTML,
disabled previews and interrupted or rejected content keep their source.

## Verification

- Check same-name inline references, quotes, annotated files, and voice playback
  through interruption and return; verify original annotated images stay private.
- Read mixed scripts, wrapped code, tasks, math and quotes in RTL, large type
  and both themes. Check links and selection beside punctuation.
- Follow repeated footnotes and return with keyboard focus. Check Find and
  read-only Share.
- On Android, check independent sections across scrolling, copying and
  opening a Find result inside a collapsed section.
- Check that wide tables keep words and images readable and copy cleanly.
- Swipe a mixed gallery with tall pages, missing posters and restricted media.
  Check labels, focus and framing with reduced motion.
- Compare selected source, complete code copy and return from Full Code.
- Check HTML preview text, blocked interactions and source recovery.
- Open a diagram, zoom and copy it. Check readable source after failure.
