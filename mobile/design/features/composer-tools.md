# Composer tools

## Add to chat

Open `Add to chat` from `+` in the [composer](composer.md#input-layout).
Show `Clear draft` in a separate destructive row when the draft has content.
On iOS also show it for [draft errors](drafts-and-delivery.md#draft-persistence)
even when the editor is empty.
Reach workflows by typing [`/`](#slash-workflow-suggestions).

- **Android** uses a plain `Background` panel with flat rows and inset
  hairlines. Show an `88dp` `Camera` tile when available, `All photos` and
  `Choose Files`. Launch the system photo picker without library access or
  recent thumbnails. Follow with value rows for [Chrome profiles](#chrome-profiles)
  when applicable, [Templates](#templates) (`layout-grid`), [Model](#per-chat-settings)
  when space is tight and [Visualization](#visualization) (`chart-column`).
  Omit Templates and Visualization in For You. Open grouped subpages in the
  [same panel](../shared/motion.md#adaptive-panel-transitions). Back steps up.
  Drag or scrim dismisses the panel and restores the draft, cursor and keyboard
  or `+` focus. Keep conversation Snackbars above the panel without reflow.
- **iOS** opens a native sheet from compact or medium to large. Start the
  `88pt` strip with `Camera`. With full or limited access, include up to `24`
  recent photos and videos with duration badges. Pin `Add N` for multiple
  selections. Follow with `All photos` (`images`), `Scan Document` (`scan-text`)
  when available, `Choose Files` (`folder`) and [Templates](#templates-on-ios)
  (`layout-grid`). Where supported, add `Connectors` (`plug`) and `Devices`
  (`monitor`). Show `Confirm settings` with a warning for unconfirmed connector
  changes. Use `trash-2` for Clear.

### Templates

iOS follows [Templates on iOS](#templates-on-ios). On Android, in new chats,
replies and forks, show a grouped list with `Search templates`.
Identify each template by name, kind and source, including workspace owner
when known. Put accessible workspace items above built-ins. Keep confirmed
items usable if one source fails. Offer posters, technical images and product
materials only with confirmed access to the extra image categories. Wait for
possible matches before showing `No templates available` or `No matching templates`.

Preserve the query, visible row and offset across configuration, rotation,
Back and newly arriving results unless the user searches or scrolls again.
Keep settings and the original text selection. For a built-in presentation,
offer `HTML` (default) and `PPTX` under `Output format` unless the catalog
limits the template to `HTML`. In that case, lock the selection to `HTML`
even after restoring settings or refreshing the catalog. Keep the user's
previous choice for when both formats are available again.

When available, show `Color theme` starting with the template theme.
`Insert template` applies the displayed format and theme. Other templates
insert on tap.

- Replace the selected text or insert at the caret in the original field, then
  close. If the position no longer matches, keep the query and settings open
  and show `Couldn’t insert here. Choose a new position in the draft.` If the
  editor disappeared, dismiss without editing any other field.
- Back, dismissal or loss of access leaves the message intact. Return an
  initially folded, unfocused composer to that state with the keyboard hidden.
- Keep title and settings together, even for identical names. Follow
  [inline reference styling](conversation-content.md#inline-references).
  Keep a fitting title together even with spaces and wrap longer titles at
  word boundaries. Leave Visualization and other content untouched. A template
  alone enables Send. Choosing it never sends, starts generation or grants access.

### Templates on iOS

A message follows at most one template, shown as a card instead of inline text.
Choosing one never sends it.

- **New chat:** while the draft is untouched, offer `Slides`, `Website` and
  `Image` as gray pills above the composer. A pill becomes the task chip beside
  `+` and changes the placeholder. Above the composer show two rows of covers
  with `See all N`, or one row when the keyboard leaves too little room. Hide
  the offer once the draft has content. Existing chats never show it.
- **Choosing:** a cover in the tray selects at once and folds the tray. A cover
  in the full list opens its preview with `Use this template`. Keep the keyboard
  as it was.
- **Motion:** the pills, tray, card, input and the greeting above them unfold
  together with [disclosure](../shared/motion.md#shared-mobile-motion-tokens)
  timing. The greeting never jumps to its new place.
- **Selected card:** show cover, name and kind above the composer. Tap to
  preview, change the theme or `Change template`; `circle-x` removes it. The
  task stays in a new chat and leaves with its template elsewhere.
- **Full list:** `See all` and Templates in `+` open one sheet. Under
  `Search templates`, choose the kind with the Search page's filter chips.
  Put `Your templates` first and mark the chosen cover with an amber frame and
  check. Show two covers per row on a phone for every kind. Without a match offer
  `Describe it instead`.
- **Preview:** open the template full screen, out of its cover. Run slides, pages
  and pictures edge to edge under one another; run a website live, start it
  below the controls at the top and let it run on under the panel to the bottom
  of the screen. Never fill in behind the panel. Float one small panel over them:
  name, page counter, color themes and `Use this template`. Never offer other
  kinds here. Show every slide, also when the catalog has only a cover, and
  recolor every slide with the theme. When they cannot be drawn, keep the cover
  and offer `Try again`.
- **Task chip:** its `x` removes the task and its template at once and keeps the
  text. Its name opens Template, `Slide count` and `Output format` for slides,
  output size for images, and `Switch task`, which drops the template. A web-only
  template locks the format and says why.
- **States:** a failed catalog keeps Send available with `Try again` in the
  tray. A template that is no longer available turns its card red and blocks
  Send until it is replaced or removed.
- **Sent:** show the card above the message bubble. It has no settings.

### Visualization

For each new message, reply or fork, show two scrolling groups with trailing
checks. Choose one `Output format` (`No preference`, `Presentation`, `Website`,
`Spreadsheet` or `Report`) and any combination of `Chart types`. Apply changes
to this draft immediately. Align `Clear selections` with row text and clear
both groups together.

Show format and charts in selection order on a flat `ComposerFill` row above
the editor. Use a one-line `labelLarge` action with `chart-column` and a
separate `x`. Ellipsize visually and announce all choices. Tap to edit and
return directly. If space above the keyboard runs short, keep the summary in
Add to chat and announce it on `+`.

Preferences alone neither enable Send nor sync to other devices. Attach them
on submission and free the editor immediately. Restore unconfirmed choices
after reopening. Retry uses the submitted choices and preserves any new edits
or clearing, even if the same preference is chosen again.

### Per-chat settings

Use the [model panel](models.md#model-panel) for `Okou`, catalog models,
personal subscriptions, `Thinking effort`, and `Speed` options. New chats
inherit member defaults, draft overrides apply to that chat alone on creation,
and running tasks keep their original settings.

Show the model mark before the mic in the open editor, with a warning when
unavailable. On short Android windows keep it in the capsule at `>= 480dp`
width and move it into Add to chat as `Model` at narrower widths.

- **Android** keeps the mark visible (disabled while draft/defaults are still
  loading, hiding only when `Okou` is confirmed as the sole choice per
  [Model panel](models.md#platform-differences-model-panel)), disables choices
  during first send or sync, and saves changes immediately without blocking
  Send. Changing `Thinking effort` alone keeps the current speed if still
  supported; an existing chat on `Ultrafast` shows it in `Speed` with `Standard`
  and `Fast` unchecked. If no catalog loads, disable `Model` with `Couldn’t
  load`. Revert only failed edits with `Couldn’t save the model change for this
  chat.` or, when unconfirmed, `Couldn’t confirm the model change for this
  chat.`
- **iOS** follows [Model panel](models.md#platform-differences-model-panel)
  (committing model, effort, and Fast mode together on `Done` and discarding on
  dismissal).

## Suggestion panel

Open suggestions at a single caret inside a `/` or `@` token starting the
field or following whitespace. Ignore selections, full-width punctuation,
email addresses and paths such as `/tmp/build.log`. Work in the active text
field or quote note. Typed and pasted lookalikes stay plain text. Choosing a
result never runs a command, uploads, sends or grants access.

- **Android** uses one shared non-focusable `FloatingControl` popup (`20dp`
  corners, at most `264dp` high, `8dp` clearance above the composer and below
  the app bar) animating over `150ms` (`press` ease-out on entry and exit:
  `0%` ↔ `100%` fade, `96%` ↔ `100%` scale around bottom center, and `6dp`
  upward lift within the `8dp` gap). Query updates and `/` ↔ `@` switches
  replace rows in place; dismissal drops interaction and accessibility
  immediately and reverses cleanly if reopened. Hide the reading jump and offer
  `Dismiss suggestions`. Use rows of at least `48dp`. If a full row cannot fit,
  open a full-screen picker after text composition finishes.
- **iOS** uses a floating card with a subtle shadow above the composer. The
  mention card has no header and stays inline in tight spaces.

## Slash workflow suggestions

Offer workflows and authorized skills separately. A workspace skill takes
precedence over a personal skill of the same name ignoring case, without
changing previously bound references. Insert a workflow as plain command text
with a trailing space and preserve newlines. Insert a skill as one
[reference](drafts-and-delivery.md#references-from-another-device) with its
original workspace, name, scope and path.

Use the [catalog cache](../shared/state-and-feedback.md#catalog-memory-cache)
for the signed-in workspace, confirmed Project and connected folder. Include
the current Project even when archived for replies. Show confirmed results
immediately and refresh quietly on skill changes and reconnect. Retain
workflows when Project access or skills are unavailable.

- Use `Search workflows` / `Workflows` or, in connected Projects, `Search
  workflows and skills` / `Workflows and skills`. Show `Loading workflows`,
  `No workflows available`, `No matching workflows` or `Workflows are temporarily
  unavailable` as appropriate. Show `Loading skills` only for a known connection.
  Keep usable results and report `Couldn’t load skills` in the header.
- Rank exact, prefix, contiguous and then fuzzy matches (from three characters)
  without regard to case. Break ties by recent use. Bare `/` starts with up to
  three recent choices, then remaining private before shared workflows.
  Count complete accepted workflow commands outside quotes and skills.
- Preserve labels, hints, grouping, order and popup height while navigating
  the same query, including uncommitted typing. On tap or Enter accept only a
  still-available match. Withdraw removed, renamed or rebound choices at once.
- Pair a `bodyLarge` workflow name with a monospaced `labelMedium` `/command`,
  optional `Workflow · ` prefix and `bodySmall` description. Show skill `/name`
  above `Personal skill` or `Workspace skill`. Match descriptions after names.
  Keep hints and description in one ellipsized secondary line outside the draft.
  On iOS, label skills from the connected folder `Project skill`. When the
  menu is titled `Skills`, both platforms use `Project skill` for those files
  and `Okou skill` for saved Okou commands in the same list.

## At-sign mention suggestions

Offer titled chats, artifacts from the user's visible chats across the workspace
(including outside Projects), linked computers and connected-folder files and
directories. List linked Android phones as computers. Include shared and
offline devices. Omit devices without a connection. Disambiguate artifacts
by source chat. Project names can label chats but are not results.

When artifact ranking is enabled, offer up to three presentations, websites,
documents or spreadsheets. Match title prefixes before other text matches.
Within each group, prefer the current chat, then other chats in the current
project, then the rest of the workspace. Show recent edits first within each
scope. A new chat outside a project has no preferred scope.

Insert one bound [inline reference](conversation-content.md#inline-references).
A single arrow press crosses it and Backspace removes it as a unit. Allow a
reference-only send. Opening [New chat from a computer](computers.md#new-chat-and-system-usage)
on Android prepends `@Computer name` and a space to the existing draft while
keeping the selected computer's identity.

On Android title the panel `Mention an item` with paths or `Insert a reference`
otherwise. Show a `20dp` symbol, localized type and up to two `bodyLarge` title
lines. Rank prefixes above substrings. Share six places between chats and
artifacts (up to three artifacts). Add up to three computers and eight path
matches in the computer's order. Show `Searching…` while checking the connection
or awaiting committed text. Keep local matches usable when paths are unavailable.
Drop stale results on permission, workspace or destination changes. Keep `@Title`
(title alone for artifacts), snap taps to boundaries and turn partial keyboard
edits into plain text. Copy and cut omit the display prefix.

### Chrome profiles

Keep saved profile names with their computer as one selection in synced drafts.
On Android with profiles enabled, show one `Chrome profiles` row (`monitor`)
per computer occurrence in reading order, numbering repeats across text and
quotes. List compatible profiles under existing Computer Control access.
Distinguish identical names by ID. Preselect saved profiles. At `32` selections
per occurrence, disable unchecked rows. Allow deselection even for unavailable
profiles. `Apply` changes only that occurrence and focuses the text field or
quote note containing it. Back discards edits and returns keyboard focus to
the same row in `Add to chat`.

For missing profiles or load failure show `Check Computer Control and connect
a Chrome profile in Okou Desktop.` and `Try again`. If the draft changed, show
`The draft changed. Reopen Add to chat.` without retrying.

## Verification

- With ranking enabled, check that three newer images leave room for a matching
  document. Compare a recent edit in the current chat with a match in another
  project, then confirm that a title prefix wins across projects.
- Check Add to chat, nested Back and focus return with the keyboard open.
  Mention the same computer in text and a quote note, then apply profiles to
  the other field and check that only its selection changes.
- Pick between same-name templates in a quote and check cancellation and a
  changed insertion position.
- Select `PPTX`, then restore the picker after the template becomes HTML-only.
  Check that it shows and inserts `HTML`. Verify that a template with both
  formats or no listed restrictions still allows `PPTX`.
- On iOS pick a template with the keyboard open and closed, switch task, remove
  it, then send. Repeat with a failed catalog and an unavailable template.
- Check chart-only choices, clearing and retry with large text.
- Compare the speed after changing effort and after switching models. Check
  dismissal and failed saves against the saved settings.
- Compare a workflow and two same-name skills. Verify keyboard choice after
  the list changes and in a short window. In the `Skills` menu, confirm that
  choosing `Project skill` keeps the folder reference and choosing `Okou skill`
  inserts the plain slash command.
- Compare a linked Android phone with an unlinked device. Check offline
  computers, revoked access and repeated profile names. Delete one reference
  and verify neighboring text and bindings.
