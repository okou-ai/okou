# Inbox, Projects, and workspace search

## Home toolbar

The chat list is workspace home on phones and wide windows. Center its toolbar
within the pane with a 720dp width cap. Place the
[workspace avatar](workspace.md#workspace-identity-and-switching) at the
start, then the [shared search bar](../shared/components.md#search-bars-and-filters)
using the remaining width, then two separate action slots. Use the [app bar
insets and icon targets](../shared/layout-and-navigation.md#app-bars).

- The avatar and first action slot are each 8dp from search. Actions are
  4dp apart. Without an update, show Filter and a direct Settings button.
  With an update, show Update then More, listing Filter then Settings.
  Keep the search width stable. The update's [visual states](app-updates.md#entry-and-presentation)
  fit the first action slot.
- The entire search pill opens the unified workspace search and tool hub,
  with its own focus and accessible name `Search workspace`. Use one line.
  At less than five base-font units of text space, shorten the prompt to
  `Search`. At less than two units, center the search icon. Keep the full
  accessible name. Workspace search opens with the expanding search field
  described in [workspace search](#workspace-search).
- Place [For You](for-you.md#inbox-entry) in the scrolling Inbox directly
  below the home toolbar before Projects and chat rows. Do not add a
  separate Home shortcut bar or Settings fallback entries for Workflows,
  Connectors, or Artifacts; all three live inside the unified
  [workspace search](#workspace-search) hub while keeping their contextual
  entries from conversations, Chat Options, and automation rules. Put New
  Chat at the list's bottom end as described below. Open a Project's new
  chat from its row menu or its empty section. See
  [Project targeting](composer.md#project-target).

## Filters and bulk read

| Filter     | Content                                                                                 |
| ---------- | --------------------------------------------------------------------------------------- |
| `Inbox`    | Default. Unarchived chats and applicable Projects.                                      |
| `Unread`   | Unmuted unread chats, including individually archived chats. Running chats are omitted. |
| `Archived` | Archived chats and Projects. See [Project management](#project-management).             |
| `Muted`    | Muted chats, including those independently archived.                                    |

Filters affect the list pane only. Keep each filter's own scroll position.
Inbox leaves the filter header out. For other filters, show a header on the
list surface in loading, content, and empty states. Start the title at the
row text edge using a 16dp matching Outlined icon, an 8dp gap, and
`OnSurfaceVariant` `labelLarge` (14/20sp, weight 500). Use 4dp top spacing
and at least 12dp to the trailing `Back to Inbox` `TextButton` with default
`Primary` color and a 48dp minimum target. Align the trailing text with
the row's inner end. Allow both sides to wrap at narrow widths or large
text. Announce the filter name as a section heading. Returning to Inbox
restores its previous position and list focus.

Use `DropdownMenu`. Put `Mark all as read` first, followed by a divider
and the four filter choices. Put `New Project` last, below a divider after
`Muted`. The filter choices use the shared 24dp icons, 12dp gap and trailing
check for current selection. Align the action labels with the filter labels.
During workspace preparation, allow opening the menu when New Project is
available and keep the filter choices disabled until the list is ready.
After filter selection return focus to Filter or More, whichever opened the
menu. System Back in the Filter submenu returns
to its item in More. Tap outside or press Tab to close the entire menu.
Toolbar actions have identical chrome across filters.

Enable Mark all read when the current indicators show an eligible unread
chat in the workspace, including inside a collapsed Project. The action
applies to the workspace, and the server selects the chats to acknowledge.
Disable the action during submission and keep the list usable. Refresh the
indicators after the request and show `No unread chats` under the header if
the refreshed Unread filter is empty.

## Chat and Project rows

Place Projects before chats outside Projects. In each group show pinned
chats first, then a thin separator and ordinary chats. Unread, running and
draft changes update their row without reordering. For confirmed state
and list sync see [reads and local state](#reads-and-local-state).

Place the first Project or chat row directly below For You when adjacent.
In a short viewport, the inline New chat action keeps its own spacing
when it follows For You. Place the first chat outside Projects directly
below the last Project section, with a 0dp gap in both expanded and
collapsed states. Keep each Project header and its indented children
together.

Use the [shared ListItem](../shared/components.md#list-rows) padding, resting
and hover shape. Override selected, pressed and focused shape with a full
row-height pill. The 2dp keyboard focus line is inset 3dp. Use single-line
16/24sp text with full accessible title, falling back to `New chat` (localized
`composer_new`) when untitled or provisional. Weight is 400, rising to 600 only
where an unread dot is visible. When a mounted row's title changes in place
(initial generated title or rename), run the
[200ms subtle vertical shared-axis title crossfade](../shared/components.md#in-place-motion)
keyed by chat ID so initial display, scroll reuse, resizing, and reduced motion
update directly without animating. Use the selected theme treatment for the
current two-pane chat independently of its placement or state.

| Slot or state     | Specification                                                                                                                                                                                                                                             |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Leading           | Project folder and draft `edit_note` are 18dp in supporting color, 8dp from the title. Without a draft, start title at the normal inset. Project expansion chevron is 16dp with 6dp gap to the name.                                                      |
| Project children  | Indent the start by 24dp with a 1dp decorative `OutlineVariant` line. Use the same end alignment as chats outside a Project.                                                                                                                              |
| Trailing          | Reserve a centered 16 × 16dp slot 8dp after the label even if the slot is empty. Unread is an 8dp solid `Primary` dot. Muted is a 16dp supporting-color bell. Running uses the pulse below.                                                               |
| Chat state        | At most one symbol, in priority order muted, running, unread. A running chat hides any unread indicator until the next eligible server result. A draft icon may coexist with any end state. Queue-only delivery keeps the ordinary muted or unread state. |
| Muting            | Exclude a muted chat from Unread and bulk read, and omit its read toggle shortcut. Runs continue. Unmute marks the latest message at that time as read, with subsequent messages following the ordinary rule.                                             |
| Collapsed Project | Count unmuted unread and running children within the current filter and announce nonzero counts. Show unread first, then running, otherwise an empty slot.                                                                                                |
| Expanded Project  | Use regular Project text and individual child indicators. Keep focus on the toggled header. Animate just the child-list height over 250ms standard easing, or reflow immediately at reduced motion.                                                       |

Keep chat rows at the same measured height for a given font even when the
draft icon is added or removed. Restore focus by surviving item, and check
text and state contrast on resting, selected and pressed colors.

In an expanded empty Inbox Project, show `New chat in this Project` as
one full-width child ListItem. Align its 18dp `edit_square` icon and
single-line regular label with a draft chat, using the same inset, 8dp
gap and measured height. Use `Primary` for the enabled icon, label, and
state layers (see [color exceptions](../shared/components.md#color-exceptions)),
default `ListItem` disabled content color when disabled, and `OnSurface`
for the independent keyboard focus outline. Ellipsize the label and keep
its full accessible name. Wait for a confirmed chat list and count
provisional children as content. Count the action as one row when
staggering running indicators so the following rows stay in phase.

### Running pulse

Use a breathing hollow `Primary` ring with a soft exhale-only outer ripple
inside the 16 × 16dp slot so the running indicator stays calm and visually
distinct from the solid 8dp unread dot (with no center dot). Maintain at least
3:1 contrast against the adjacent row across every frame.

- Run a 2.4s cycle driven by an asymmetric cosine breathing envelope `b(u)` for
  normalized progress `u ∈ [0, 1)`: inhale over `u ∈ [0, 0.42)` (1008ms) via
  `0.5 - 0.5 * cos((u / 0.42) * π)` and exhale over `u ∈ [0.42, 1)` (1392ms)
  via `0.5 + 0.5 * cos(((u - 0.42) / 0.58) * π)`.
- Draw the always-visible inner hollow ring on top, breathing its radius
  between 2.95dp and 3.75dp (`2.95 + 0.80 * b`) with a 1.58dp stroke and
  modulating `Primary` opacity between 88% and 100% (`0.88 + 0.12 * b`). This
  keeps the center strictly hollow and maintains at least 3:1 contrast across
  every palette and row state on every frame.
- During the exhale window `u ∈ [0.36, 0.94)` (1392ms), emit one soft outer
  hollow ripple beneath the inner ring for `p = (u - 0.36) / 0.58` and
  `ease = 1 - (1 - p)^1.6`: expand the radius from 3.80dp to 7.40dp, taper the
  stroke from 1.15dp to 0.73dp, and fade opacity `0% → 46% → 0%` via
  `0.46 * sin(p * π)`. Leave `u ∈ [0, 0.36)` and `u ∈ [0.94, 1)` free of any
  outer ripple so each breath includes a quiet inhale and rest interval.

Use a shared 2.4s clock, offset adjacent rows by 200ms and repeat the phase
every 12 rows. Play while the app is in foreground and the mark in view.
Scrolling and refresh keep the clock and row geometry. Reduced motion shows two
static concentric hollow `Primary` rings (inner 3.2dp radius, 1.60dp stroke at
100% opacity; outer 6.1dp radius, 1.15dp stroke at 50% opacity) with no center
dot. The conversation activity row keeps its own
[four-petal Okou running mark](conversation.md#activity-and-stop).

### Row gestures and menu

Tap opens a chat. Tap, Enter or Space on a Project toggles it. Long press
uses Android timing and haptics. Right-click and the keyboard context
command open the same anchored `DropdownMenu` immediately. Begin with the
first action. The row already displays its name. Chat actions include pin,
pin order, eligible read toggle, rename, move, mute, archive and delete.
Project actions include new chat inside, rename, archive or restore, order
and delete as availability allows. Archived Projects omit the new-chat
action in their menu and expanded empty row, including in Muted.

In a left-to-right list, swipe a chat right for read/unread and left for
archive/restore. Swipe a Project header right for `New chat` with the
edit-square icon. The gesture is available when the Project is not archived
and the existing new-chat action is available. A left drag on this header
keeps it stationary and preserves its expansion state. A tap toggles
expansion. Only the header translates during a right swipe, including when
the Project is expanded. On a qualifying release, open the existing Project
new-chat editor with the swiped Project as the default destination and retain
the shared [workspace draft](composer.md#draft-persistence). Mirror the sides in a
right-to-left list. Keep screen-edge gestures for Android and vertical drags
for list scrolling. Clip the moving row and reveal to its full-pill outline.

The row follows the first 40dp of horizontal finger travel 1:1. Resistance
then builds smoothly. Every additional 50dp of finger travel roughly halves
the remaining distance to the 112dp reveal limit. A 72dp drag reveals about
66dp and a 112dp drag reveals about 86dp. Both sides follow the same curve
when dragging out or back.

Use the selected theme pair before the threshold. For chats and Projects,
align the action with a chat row that has a draft icon. Center the group
vertically with the same ListItem inset (16dp for touch), 18dp icon, 8dp
gap and regular `bodyLarge` title (16/24sp, weight 400). At the end edge,
place the icon after the label so it stays nearest the outer edge. Keep
the text in its normal reading order.

Anchor the icon and single-line label to that edge throughout the drag.
Use short, natural translations and clip the group at the moving row edge,
even through a letter. Never hide or swap the label based on available
width. Keep the full action names in the menu.

A swipe is ready when the finger's
horizontal displacement is at least 72dp and at least 1.5 times its vertical
displacement, on an enabled side. Change to the accent pair and scale the
icon to 112% over 150ms standard easing. Threshold entry can use
`GestureThresholdActivate` haptics. Dragging back out of the ready state
restores the earlier appearance. Commit only on release while the finger
still meets those conditions and the held side matches the release. For a
short or cancelled gesture or a declined action, return the row over 200ms
with standard easing. When a chat archive or restore swipe is accepted,
apply the existing optimistic write immediately.
If the chat leaves the current filter, continue from its visible drag offset
in the swipe direction over 150ms accelerating exit and close its measured
list slot over 200ms standard easing, with these group rules:

- When the final Inbox child leaves an expanded Project, reveal its new
  chat action in place. Keep one child row of space throughout the handoff
  and enable the action only once the exit finishes. During overlapping
  exits, keep the action with the last chat swiped. If a different chat
  returns, close that space as the chat returns. The row below must
  stay still once it reaches its final position, even when the top chat
  is partially visible. Removing an earlier exit must not scroll the
  action out of view. If a list update changes
  which chat belongs in that space, show the latest confirmed or
  provisional child there. If the update removes the only other child,
  keep one row for the action. If sync removes the chat revealing the
  action while earlier exits are still shrinking, keep the action in
  place without a gap. A replacement child must also keep the visible
  part of that slot when the top of the row is offscreen.
- Keep the separator at full height while both pinned and ordinary chats
  remain, even if the surviving pins are above the viewport. Close it with
  the last chat on either side. A closed separator stays closed while a
  returning chat takes the place of one leaving on the opposite side.
- If one chat returns as another leaves on the same side of the separator,
  keep the separator at full height while they occupy at least one row
  together. Apply the same rule to the Project header in Archived.
- When restoring the last match removes a Project from Archived, close
  its header with its children. The departing header is visual only. If
  another match arrives during the exit, show the Project and its new
  match without reserving an extra row for the restored chat. If the
  Project itself becomes archived during the restore, all its children
  belong in Archived. Return the chat and any closing header or separator
  together from their current positions.

If the row stays in the current filter, return it from the drag offset over
200ms standard easing. Reverse an interrupted exit from its current offset
and slot size. When a row, Project header or separator is at the top of
the viewport, close its visible part and keep its scroll position until
the exit finishes. A reversal in the last frames must still restore the
original position, even when a second chat is leaving. The following
row must settle without bouncing, including in a group with no visible
header or separator.

If closing the row brings the list to its end, reverse the automatic
scroll as the row returns. If a separator or Project header was partly
above the viewport, restore the same visible portion as it expands.
Track the first remaining visible row if sync adds or removes chats
above it, even when the original top chat disappears. Keep the last
row above the floating action when already at the end. Leave the user's
own scrolling in control.
At zero animation scale update directly. Keep system-edge gestures, list
anchoring, and confirmed Undo. Menu actions and background list updates do
not initiate swipe completion motion.

A horizontal drag on a returning chat or the empty Project's new-chat
row does not count as a tap. Keep ordinary taps and vertical scrolling
available. A drag that starts during the return cannot submit another
action.

## New chat action and list bottom

Use the standard Material 3 `ExtendedFloatingActionButton` with
`edit_square` and `New chat`. Its defaults use `PrimaryContainer` /
`OnPrimaryContainer`, a 56dp height, 80dp minimum width, 16dp corners,
24dp icon, a 12dp icon gap, 16dp start and 20dp end padding, and
`labelLarge`. Use the default elevation, Level 3 (6dp) at rest, focus and
press and Level 4 (8dp) on hover. Keep the native component's motion.
When the workspace cannot start a new chat, keep the same geometry and
disabled button semantics. Use 12% `OnSurface` for the container, 38%
`OnSurface` for the icon and label, and 0dp shadow in both placements.

In both modes, align the action to the logical end of the row containers
inside the centered list column, which is capped at 720dp. Use the list
inset of 16dp below 600dp wide, 24dp in wider single panes, and 12dp in
two panes. In normal height pin it 16dp from the available bottom. The
wide composer follows that bottom baseline. Extend the list to the navigation
safe edge and reserve scroll padding based on the persistent control so
the last item can clear it by 8dp. Put Snackbar 8dp above the button.
Measure available height from the home toolbar bottom to the navigation
safe edge. Below the larger of 216dp and nine base-font units, place the
button at the start of the list, end aligned, with 8dp above and below,
using the list's side padding. Snackbar uses the available bottom edge
in that mode. Keep the visible anchor and focus through mode changes, and
continue following the end when already there.

## Reads and local state

Show usable scoped list and Project cache on open or return to foreground.
Sync list and indicators independently, each with the shared ongoing
backoff while the foreground needs that account and workspace. Keep their
retry counts and next attempt times across all four filters. A successful
read resets its own counters. End requests and timers with the scope,
permission or process. Use the list progress conditions in [refresh
priority](../shared/state-and-feedback.md#refresh-priority).

Chat list and Project persistence follow the [silent cache recovery
rule](../shared/state-and-feedback.md#data-patterns). Keep confirmed rows
usable and let a later successful sync retry the save, even when the server
has no newer changes.

Persist the last confirmed unread snapshot, including empty, by account
and workspace. Use it immediately regardless of age. Fetch again on
subscription recovery and update in place. With no unread snapshot,
establish the result before presenting empty Unread. Auto-read uses the
[visible message boundary](conversation.md#automatic-read).

Store Project expansion and list position locally. With no saved state,
use Inbox with collapsed Projects. Toggle immediately and persist silently.
Read and write failures preserve current expansion, anchor, and focus.
Use the latest toggle if recovery finishes after the user has changed it.

## Project management

- Archive or restore the Project from its row menu. Preserve child
  membership, independent archive and pin states, drafts, running tasks,
  group order and local expansion. Inbox and Unread omit the archived
  group and its children. Archived keeps the group even if empty and
  expands to all children. A nonarchived group there shows only its
  independently archived chats. Muted groups muted children and shows
  an archived label on a matching archived Project. Search still covers
  authorized chats.
- A new unread terminal task in an unmuted child can restore the Project
  through server synchronization and return it to its former order.
  Count only newer unread tasks in the Project's summary and Unread
  after archival.
- Inbox's `Move Project up` and `Move Project down` move the full group beside the
  adjacent visible Project, including when collapsed. Disable the boundary
  option. Preserve hidden groups' relative order and all child ordering.
  Close the menu on submission and gate repeat actions. Keep focus on a
  moved header and scroll only as needed to reveal it. When it leaves the
  filter, focus the list. On failed order or archive, restore confirmation
  and show the originating list's Snackbar.
- A pending Project deletion does not disable another Project's rename,
  delete, archive or reorder actions. Keep conflicting actions on the same
  Project unavailable. An in-progress archive reserves that Project; a
  reorder reserves its source and target until the operation finishes, even
  if synchronization confirms the new order sooner. Allow independent
  rename and delete actions on other Projects, while keeping one naming
  submission and one organization operation at a time. A rejected operation
  restores only its own unconfirmed change and reports its own failure.
  Keep Move chat available on unrelated chats. Hide it for a chat whose
  displayed or last confirmed membership is in the deleting Project until
  the deletion settles for that chat.
- The Filter menu opens New Project even when the list is empty. Use
  `create_new_folder` in the standard 24dp leading icon slot. Use the shared
  adaptive panel, an outlined field labelled `Project name`, and the
  `Cancel` / `Create` action pair. Focus the field on open. Trim ends,
  require nonblank input, and validate the 120-character limit at
  submission with `Project name must be 120 characters or fewer.` under the field. Short
  height allows scroll to actions. Cancel preserves filter and scroll
  and restores keyboard focus to Filter, or to More if an update occupies
  the Filter slot.
- For standalone creation, Create freezes the name and disables repeated
  submission and close with `Creating…` in the original action. An unknown
  result checks the same creation with `Checking…`. On rejection or if the
  check ends without confirmation, reenable editing and show
  `Couldn’t create the Project. Your name is kept.` under the field.
  After an inconclusive check the Project may already exist. While the
  result is unconfirmed, submitting the same trimmed name from the retained
  editor checks the original creation again. A matching result confirms it.
  Any safe replay uses the original request and Project identity. A
  different name starts a new creation. On confirmation close the panel
  and show one expanded new Project at its server order. Switch to Inbox
  from other filters, scroll into view if needed, and focus the new row.
  Keep the detail pane's chat, position and draft. An expanded empty active
  Project offers `New chat in this Project`. Creating a Project with a
  new chat uses [first-send confirmation](composer.md#first-send-confirmation).
- Rename Project uses the same naming panel. Rename Chat shows current
  name in the field with accessibility name `New name`. Saving uses
  `Saving…` in place. Confirmation closes the form and updates list,
  search and app bars. Failure keeps new input and confirmed title and
  uses field guidance `Couldn’t save. Your changes are kept.` in the form.
- Project deletion uses the same destructive confirmation flow as
  [Delete Chat](#list-writes-and-undo): explain that its chats move outside
  Projects and running tasks continue. Confirming closes the dialog
  immediately and optimistically projects the removal—hiding the Project
  group and moving its chats outside Projects while preserving messages,
  drafts, active runs, original global pin order, filter visibility, and
  conversation app-bar Project subtitle synchronization. Recover an unsent
  Project new-chat draft in workspace New Chat (`Outside Projects`) without
  losing draft content. Recoverable safe-to-replay failures use the shared
  bounded automatic retries with the same idempotent operation identity. On
  terminal failure or unknown result without confirmation, remove only the
  unconfirmed deletion projection while retaining newer confirmed state,
  restore the Project group and child membership and order, show one
  `Couldn’t delete the Project.` Snackbar in the originating list pane,
  and continue normal sync.

## List writes and Undo

Project expected changes for archive/restore, pin/unpin and pin order,
mute/unmute, explicit read/unread, chat move, and Project organization
and deletion immediately. Coalesce the same pending action on the same
object. Continue normal sync under the projection. On bounded failure or
unknown result remove just the failed projection and keep newer confirmed
state. Restore the row or Project group by current filter and order. A
separately confirmed matching result settles the operation. Show one
failure Snackbar from the source pane for a failed intended change. See
[shared write results](../shared/state-and-feedback.md#write-results-and-reconciliation).

On confirmed chat archive or restore show `Chat archived` / `Chat unarchived` with
Undo. On manual read within Unread show `Chat marked as read` with Undo after
confirmation. The inverse restores the original attribute and repositions
the row by current filter and sort. Other successful projected changes
use visible results. Pin and mute can be reversed from their menu.
After a mute or unmute change is confirmed, allow the row menu and subsequent
actions while unread and running status refreshes continue. Keep repeat or
conflicting actions gated while the mutation and its confirmation attempt are
still running; preserve the normal terminal failure behavior. Unmute still
acknowledges the latest message before changing the mute state.
Bulk read uses confirmed indicator refresh to update the list after the
workspace write. A failed request reports `Couldn’t mark chats as read.`

Open the shared `Move chat` panel from the row or conversation menu. Show
`Outside Projects` first when the chat is in a Project, then `New Project`,
then active Projects in list order except the current one. Show the panel
even when `New Project` is the only choice. Selecting an existing destination
moves the chat directly. Selecting `New Project` opens the shared name form.
`Create and move` creates the Project and moves the same chat in one operation.
Keep the name on failure and reuse the original operation when checking or
retrying an uncertain result. Cancel keeps the chat's current destination.
A move into an existing collapsed group moves focus to its header.
Retain Project expansion and list anchor. Preserve a global pin order
across Project moves and deletion. Moving a pin relative to a visible
neighbor preserves the order of other pins, including hidden ones, and
ties keep stable order.

Delete Chat ends the row and conversation menus. Use the same destructive
confirmation explaining loss of messages and draft, stopping running work,
and pausing associated automations. On confirmation project the removal.
Leave an open deleted chat for the list and preserve any other selected
chat. On failed or unknown result restore the row and show
`Couldn’t delete the chat.` in the list. Leaving the Inbox ends that visit's
feedback, including a failure confirmed after leaving. A deletion from the
active conversation can still report in the pane it returns to. Continue
normal sync after feedback retires.

## Workspace search

Workspace search is the unified omnibox hub for workspace search and tool
browsing (Chats, Messages, Artifacts, Workflows, and Connectors). Use the same
720dp-capped toolbar frame and [font-scaled 48dp-minimum search
field](../shared/components.md#search-bars-and-filters) as Home. Back occupies
the workspace avatar's leading slot. Clear appears inside the input when it
contains text.

Home and workspace search share one toolbar at the top of the list pane.
The 250ms transition uses the [shared motion curves](../shared/components.md#motion).

| Region                 | Motion at 1×                                                                                                                                                                                                                                            |
| ---------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Search field           | Fix the leading edge, top and height. Move the trailing edge between the Home width and a 16dp end inset with 250ms Standard easing.                                                                                                                    |
| Leading control        | Fade out the workspace avatar or Back over 90ms with Accelerating easing. Fade in its replacement in the same 48dp-minimum slot over 150ms with Decelerating easing after 60ms.                                                                         |
| Home actions           | Fade out over 90ms with Accelerating easing. On return, fade in from their full bounds over 150ms with Decelerating easing after 100ms.                                                                                                                 |
| List and search bodies | Fade out the chat list and New Chat action, or the search categories and results, over 90ms with Accelerating easing. Fade in the destination over 160ms with Decelerating easing after 90ms. Keep the panes in place while the IME uses system motion. |

While the search body exits, retain its query and selected category. Disable
interaction, accessibility and feedback in the outgoing pane as soon as the
destination changes. Return Home at its retained list position and restore
keyboard focus where applicable. On a phone, entering search from a
conversation's connector controls or returning from a search destination
shows search directly whenever the list pane was absent. In two panes, keep
the motion inside the start pane. Mirror the geometry in RTL, reverse from
the visible state on interruption, and settle immediately at zero animation
scale.

Opening from the Home search pill starts on `All` with input focus and the IME
open; opening from contextual
`Manage connectors` starts on `Connectors` with input unfocused and the IME
hidden. Update the input placeholder to match the selected category (`Search
workspace`, `Search chats`, `Search messages`, `Search artifacts`, `Search
workflows`, `Search connectors`). Clearing text keeps the active category, its
secondary filter, and input focus.

Search the current workspace, including chats inside Projects and archived
chats. Use a full page on phone or the start pane alongside the detail pane on
wide windows. Place the fixed ordered categories `All`, `Chats`, `Messages`,
`Artifacts`, `Workflows`, `Connectors` in the edge-to-edge shared `FilterChip`
strip immediately below the search pill, never adding or removing chips while
typing, and start the body directly below the strip's 48dp touch bounds. On
`All`, `Chats`, and `Messages`, the strip spans edge-to-edge with 16dp internal
start and end padding. On `Artifacts`, `Workflows`, and `Connectors`, keep a
48 × 48dp trailing filter `IconButton` (`filter_list`) separated by an 8dp gap
and 12dp end inset (aligning its 40dp state circle with the 16dp outer edge)
opening the shared anchored `WorkspaceMenu` for that category's secondary
filter, tinted with `SecondaryContainer` / `OnSecondaryContainer` whenever a
non-default filter is active.

Selecting `Messages` with a blank query focuses the search field and opens the
IME with `Enter a keyword to search`. Selecting any other category chip,
opening a trailing filter menu, or beginning a user scroll inside the results
list clears search-input focus and hides the IME.

On a category change, give the new results viewport a
[150ms fade-in](../shared/components.md#in-place-motion) from partial opacity.
The search input and category controls stay at full opacity. Typing, clearing
the query and changing a secondary filter update results in place. In two
panes, ordinary chat and tool selection switches the detail pane immediately.

Group results and loading placeholders into 16dp-inset Material 3 segmented
[list rows](../shared/components.md#list-rows) per semantic section so card
outer edges align with group headings and the leading chip at 16dp while row
text sits at a 32dp inset. Use 8dp top padding on the first group heading and
12dp on subsequent groups, with 8dp bottom padding below plain headings (0dp
when a trailing 48dp `View all` or `New` `TextButton` supplies vertical
clearance). Start unheaded segmented lists and loading skeletons 8dp below the
filter strip. Before a query, `All` and `Chats` stay strictly local—issuing no
remote catalog or search requests—and show up to eight recently opened
authorized unarchived chats in descending open time (falling back to recent
chats).

In blank `All`, place available `Workflows`, `Connectors`, and `Artifacts`
[directory entries](../shared/components.md#workspace-search-directory-entries)
in that order immediately above recents in the same scrolling list. Keep the
input focused and the IME open on entry from Home. Use the current workspace's
in-memory workflow catalog size and connected service count when available,
including a confirmed zero. Otherwise use localized equivalents of
`Yours & shared` and `Apps & MCP`. Artifacts always uses `Files & sites`.
The counts never request fresh data, and replacing a subtitle preserves the
compact card's height. Use the same category selection and IME dismissal as
the chips, including the workflow write guard. When keyboard navigation
returns to blank `All` from a directory entered through a card, return focus
to that available entry. Hide the entries as soon as a non-blank query
commits or another category is selected.

After a query, show available domain counts on the same six chips. Keep the
All chip as the aggregate scope label. Show a count for each resolved domain
and omit it while that domain is pending, failed, or unavailable. A paged
Artifacts result with a continuation shows `N+`. Expose its lower-bound
meaning to TalkBack.

In `All`, lead with up to two `Top match` entries for exact or prefix
workflow names, commands, or connector service names. Rank exact matches
first and favor personal workflows on ties. Show each promoted row once,
with its domain label. Use leading domain glyphs throughout the aggregate
results. Below Top match, show up to two hits per non-empty group
across `Chats`, `Messages`, `Workflows`, `Artifacts`, and `Connectors` with
`View all` switching to that category. Dedicated `Artifacts`, `Workflows`, and
`Connectors` categories host their full browsable catalogs in place (see
[Artifacts](artifacts-and-sharing.md#artifact-catalog),
[Workflows](workflows.md#catalog-and-detail), and
[Connectors](connectors.md#catalog)). Use default IME commitment, focus and
clear behavior from [search bars](../shared/components.md#search-bars-and-filters).

| Result    | Label and action                                                                                                                      | Data                                                                                                                                                                                      |
| --------- | ------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat      | Title with Project or archive state, opens directly                                                                                   | Match synchronized local titles. Continue during independent list sync. Indicate local coverage on failure, or unavailable chats with no list.                                            |
| Message   | Chat title and exact matching excerpt, or image description. Each hit opens its own target block and expands only its collapsed turn. | Query authorized remote hits, keeping same-query results through recovery.                                                                                                                |
| Workflow  | Name and purpose, opens [workflow detail](workflows.md#catalog-and-detail) directly (`Instructions` / `Automations` + `Use in chat`). | Match personal (`Only me`) above workspace-shared entries from the workspace catalog on non-blank `All` queries and load the full catalog, rules, and connections on the `Workflows` tab. |
| Artifact  | Name and type, opens [artifact preview](artifacts-and-sharing.md#artifact-previews).                                                  | Query the first server page on non-blank `All` queries; host the full `ArtifactCatalogModel` directory, date groups, type filter, and paging on the `Artifacts` tab.                      |
| Connector | Service name with account status or description, opens [service detail](connectors.md#service-detail-and-accounts) directly.          | Match connected services (including saved account names and identities) above deduplicated discovery matches on non-blank `All` queries and on the `Connectors` tab.                      |

When the unfiltered `Artifacts` directory refreshes the same keyword, retire
the old artifact hits and chip count. Read a new first page when `All` is
visible. Keep the aggregate page through temporary directory failures,
filtered results, chat-specific results and page appends. A workspace catalog
denial in search, the directory or chat resources immediately withdraws
artifact results and counts across all three until fresh authorized reads.
Keep unrelated search groups available.

Scope remote reads and bounded retry to workspace, query and type. For `All`,
preserve successful or cached groups. Search terms and filters retain focus
during readback. With partial results use the shared bar below filters and on
terminal failure show `Some search results are temporarily unavailable.` once.
With no usable result use the ordinary failure in the results region. Complete
successful emptiness uses the shared empty state. A single empty search type
(`Chats` or `Messages`) offers `Search all types` keeping the query and
focusing `All`. Background changes keep the first visible hit at its offset or
preserve the prior offset if it disappeared. Starting a different query or type
shows its results from the top.

On phone, opening a chat, message, workflow detail, connector detail, or
artifact preview pushes that destination full screen, and Back returns to the
omnibox hub with its query, category, secondary filter, scroll position, and
available row focus intact. Android Back first closes IME; toolbar Back exits
the hub to the originating workspace list (or originating `Chat Options` sheet
when entered from `Manage connectors`) and restores entry focus. On wide
windows, direct chat and new draft open in the detail pane while the start pane
keeps the omnibox hub or returns to the list according to the active route;
selecting a workflow, connector, or artifact keeps the omnibox hub in the start
pane and shows `WorkflowDetail`/`WorkflowEditor`, `ConnectorDetails`, or
`ArtifactPreview` in the right detail pane (with full-window expand/collapse
for previews). Guard category switches or closing the hub with the shared
discard confirmation when an inline wide workflow editor has unsaved changes.
System Back from a selected workflow, connector, or artifact closes its detail
and restores focus to the opening row when available, on phones and wide
windows. A workflow opened from a conversation or its Resources returns to
that source even when the hub is open. Returning from a source chat first
restores the artifact preview. From that chat, `Manage connectors` starts a
separate browse visit on `Connectors`. Back restores the originating `Chat
Options` sheet and preserves the original artifact and its directory state.
Starting a workflow draft from the source chat also preserves that browse
visit. Opening workspace search from the draft starts a separate visit.
Returning through the workflow restores the original artifact and query.
Opening a new artifact's source chat keeps the new visit and its Back route.

## Acceptance scenarios

- Find an artifact in `All`, remove it elsewhere and confirm an empty
  unfiltered `Artifacts` result. Return to `All` with the same keyword and
  verify the row stays gone and the chip settles at zero. Repeat with a
  catalog denial from either tab. Verify the count disappears, an older
  response cannot restore the row, and an authorized read can recover it.
- Open Workspace search on a phone in light and dark themes with English and
  Simplified Chinese. With the IME up, verify all three directory entries and
  the beginning of the recents list. Visit each directory and return to
  `All`. Check that category selection hides the IME, keyboard focus returns
  to the entry when applicable, and typing and clearing a query toggles the
  section. Compare cold and warm compact cards at the same width and verify
  that blank `All` starts no remote catalog or search reads. At 320dp and
  200% font scale, verify that the entries stack and can be scrolled fully
  into view. In a wide window, select a directory entry and open a detail
  alongside the directory. Switch categories rapidly and confirm only the
  results fade. Type or clear the query during a fade and check that results
  appear at full opacity. Repeat at zero animation scale.
- Hold or retry deletion of Project A, then rename and delete Project B from
  its menu. Settle the requests in either order, including rejecting one;
  preserve the other Project's pending state, confirmed changes and children.
  Move an unrelated chat while the delete is held. A chat detached from
  Project A gains its move action after confirmed detachment or rollback.
  Prevent duplicate deletion of the same Project. While a reorder or archive
  is pending, allow unrelated Project actions but keep its source/target and
  repeated organization submissions protected through completion.
- Hold a status refresh while muting or unmuting a chat. After the chat change
  is confirmed, reopen its menu and start another valid action. Completing or
  failing the older refresh must neither unlock a still-pending newer action
  nor replace its read/unread choice. Before mutation confirmation completes,
  conflicting actions remain unavailable. Leaving the workspace ends its work.
- Exercise all filters during loading, empty, and content. Verify shared
  status priority, persisted expansion, leading draft icon, and selection.
- Fail the local cache write after a successful chat list or Project sync.
  Verify the updated rows stay usable without a storage notice. Restore disk
  access, sync with no server changes, and verify the updated rows are
  available on the next offline open.
- Open Filter directly and through More when an update is available. Verify
  New Project appears last, with a divider after Muted and another divider
  between Mark all as read and Inbox. Check that its icon aligns with the
  other 24dp icons. Open New Project and cancel with the keyboard. Verify
  focus returns to the toolbar anchor.
- Verify Settings opens directly when no update action is visible, and
  remains reachable from More when Update takes the first slot.
- Start a Run in a chat with an unread result. Verify the running chat
  leaves Unread and can reappear when the next eligible result arrives.
- Compare adjacent running and unread chats. Check that the breathing hollow
  `Primary` ring and its exhale-only outer ripple stay visibly distinct from
  the solid unread dot throughout the 2.4s cycle, with no center dot, a quiet
  inhale and rest interval without an outer ripple, and clean ring separation
  during exhale. Verify the same indicator on a collapsed Project with only
  running chats, and verify that the active conversation row keeps the hollow
  four-petal Okou mark.
- Check the chat-list running indicator on ordinary and selected rows in every
  light and dark palette, including hover and press feedback. Measure at least
  3:1 contrast on the inner breathing ring against the adjacent row across
  inhale trough, mid-inhale, exhale ripple launch, inhale peak, exhale ripple
  peak, rest, and 2.4s cycle wrap. With reduced motion, verify the two static
  concentric hollow rings stay still with a hollow center.
- Use Mark all read with an eligible unread chat in a collapsed Project.
  Verify a single workspace submission, an updated list after refresh,
  and one failure message if the workspace write fails.
- Change width, available height, font scale and IME. Check toolbar and
  search baselines and both New Chat placements. At a
  fixed wide single-pane width, resize across the inline threshold and
  check that the action stays aligned with the rows' logical end.
- Verify that adjacent For You and Project rows meet. Check that the first
  chat outside Projects directly follows the last Project section with the
  last Project expanded and collapsed.
- Verify 1:1 tracking through 40dp. At 72dp of finger travel, check the
  roughly 66dp reveal and ready feedback. Release just past 72dp to commit.
  Hold at 112dp and 152dp to check the roughly 86dp and 97dp reveals.
  Drag back along the same curve and release inside 72dp to cancel.
  Exercise each available direction and check clipping, focus, delayed action,
  confirmed Undo and rollback to a concurrently updated list.
- Compare a chat swipe on each side and a Project swipe with a resting
  draft row. Verify the icon and label alignment before the ready animation.
  At 320dp width and 200% text size, drag out and back with a long translation.
  Check that the outer icon stays in place and the label reveals continuously
  in both LTR and RTL.
- Swipe an expanded and a collapsed Project header with an existing workspace
  draft. Verify only the header moves, the editor opens once with that Project
  as the default destination, and the draft and expansion survive Back.
  Drag in the opposite direction and verify the header stays stationary and
  keeps its expansion state. Tap it and verify expansion toggles. Check RTL
  and a short swipe. Check that an archived Project has no new-chat action
  on swipe or in its menu in Archived and Muted, including when its empty
  group is expanded in Archived.
- Commit a chat archive from Inbox and restore from Archived. Verify there
  is no release snap, only the affected slot closes, and adjacent items settle
  at their new locations. In Muted, verify a retained row returns in place.
  Check rejection, Undo, RTL, and zero animation scale.
- In a group with pinned and ordinary chats, swipe to archive the pinned
  chat directly above the separator. With another pin remaining, verify the
  separator stays visible and the first ordinary chat moves upward without a
  downward correction. Scroll the earlier pin offscreen and repeat with
  the bottom pin at the top of the viewport. The first ordinary chat must
  settle below the separator without an extra step when the pin disappears.
  With a single pin, verify the separator closes with that pin. Archive the
  last ordinary chat under a pin. Open the surviving pin’s menu during the
  animation and verify it stays open when the separator finishes closing.
- Swipe the last child in an expanded Inbox Project. Verify the following
  row stays still as the action replaces the chat. Check a narrow pane at
  large font size, consecutive swipes, early rollback, a provisional child,
  and the destination after tapping the action. Swipe on the replacement
  before tapping it and verify that only the tap opens the editor.
- Scroll until the top of the first of two Project chats is clipped. Archive
  the lower chat and then the upper one before the first exit finishes.
  The action should replace the upper chat at its original offset, with
  the next row directly below. Repeat with the upper chat pinned.
  Reverse the lower swipe while the upper one finishes. The lower chat
  should fill the available row without overshooting. If the upper swipe
  also reverses near the end, both chats should regain their bounds.
- Archive a partially visible top chat above other chats. Reverse the write
  near the end of the exit. Verify the chat returns to its original position
  and the following row moves back with it. Repeat with the separator or
  a departing Archived Project header partially visible at the top.
- With two children in a Project, swipe the partially visible upper chat
  first, then the lower chat. Reverse the first write before its exit ends.
  The upper chat should return at its original offset with the next row
  beneath it. With both chats in view and the upper one pinned, check
  that the separator stays closed as one chat replaces the other.
  Also reverse as the upper chat reaches zero height. The list must not
  scroll past that chat before the reversal can take effect.
  Repeat with two ordinary chats and with just the top pixel of a pin
  offscreen. Check the final frames for a bounce in the row below.
  Repeat with both writes succeeding and check that the new
  chat action stays in view.
- Archive the only chat in an expanded Project. During the exit, sync a
  new child into the Project. Check that the child occupies the same row
  without moving the following chat. Repeat with a provisional child.
  With two chats, archive one and remove the other through sync during
  the exit. The following chat must stop below the empty Project action
  without moving back down. Repeat with the first chat above the screen
  and the second partly visible. Keep the next visible chat in place
  when the list loses the top row and its separator together.
- Archive both children of an expanded Project in quick succession.
  During the exits, delete the last swiped chat through sync. Check
  that the next row stops below the action without bouncing. Repeat
  with the pin partly offscreen, swiping it last and syncing in a new
  child. The child should replace the pin at the same scroll offset.
- Swipe again during a declined archive or a return in Muted. Verify that
  the list stays open, the row settles in place and the next tap opens it.
- Scroll to the end of a long list. Archive the last ordinary Project chat
  below a pin and reverse the write while the separator is closing. Verify
  that the following row stays at the same height above the floating action
  throughout. Repeat just short of the end and verify the original offset
  returns. Leave only the bottom 4dp of the separator visible at the top.
  Reverse the swipe after the list reaches its end and check that the same
  4dp remain visible. Repeat with a Project header in Archived.
  During rollback, sync a new pin above the viewport or remove
  one there. Remove the partially visible top pin as well. Verify the
  remaining chats return to their original positions. Repeat with the
  chat partially above the screen while the list is at its end. Scroll
  away during the reversal and verify the list stays there.
- In Archived, restore the last match in an active Project. Check that the
  following row moves continuously into the header's position. Swiping the
  departing header must not open a new chat. Repeat while a new archived
  match arrives in the same Project. Check that the following row never
  moves below its original position. In an archived Project the child and
  header both stay in place. Archive the Project through sync during
  a child's restore. Verify that the child and header return smoothly
  and keep their original bounds. Repeat with a pinned sibling and with
  the child partly above the screen.
- In Archived, restore two matches in one Project in quick succession.
  Reverse the first write as the second swipe commits. Check that the
  following row moves up to the remaining chat without bouncing. Repeat
  in Inbox with two pins above a chat and two ordinary chats below a pin.
- Swipe the first two of three ordinary chats, then reverse the first
  write just after the second swipe commits. Check that the third chat
  returns smoothly without moving up again at the end. Repeat in a
  Project, in Archived and with the returning chat partly above the screen.
- Create, rename, reorder, archive and restore a Project with an empty
  or expanded child group and hidden neighbors. Confirming Project deletion
  closes the dialog immediately, removes the Project group with no inline
  pending row, moves child chats outside Projects while keeping original
  pin order, active runs, filter visibility, and conversation subtitle
  sync, and recovers an unsent Project draft in workspace New Chat. Retry
  recoverable transient deletion failures within the shared bounded budget
  using the same operation identity; on terminal failure or unknown result
  without confirmation, restore the latest confirmed Project, child
  membership, and order with one `Couldn’t delete the Project.` Snackbar
  in the list pane. Lose the standalone
  creation receipt and exhaust the checks. Verify the failure message and
  retained name. Resubmit that name in the same editor. Cover both a check
  that finds the created Project and a safe replay of the original request.
  Verify one Project in each case.
- Open workspace search from the chat list on a phone and in the wide start
  pane. Compare the field bounds at rest and midway through opening and Back
  at default and large font sizes. Check the fixed leading edge, top and
  height, the leading control handoff, the unclipped action fades and the
  staggered body fades. Close with a query and a selected category, and check
  the outgoing content, Home list position, and focus. Interrupt opening with
  Back, repeat in RTL and at zero animation scale, and verify that exiting
  content cannot receive additional interaction or claim feedback. On a
  phone, enter Manage connectors from a conversation and return to search
  from a detail; both show the search toolbar at its expanded width on entry.
- Search with local and remote results across all five result domains, a
  failed group, blank-query local-only `All`, and no results. Switch across all
  six omnibox categories, exercise IME dismissal on non-`Messages` chip taps,
  filter menus, and list scroll, navigate to chat, highlighted message,
  workflow detail, connector detail, and artifact preview, and verify the
  source route, focus and scroll on Back. With a conversation visible in two
  panes, open search while an Inbox deletion is pending. Reject the deletion
  and check that the restored row has no stale Snackbar in search or on
  returning to the Inbox.
