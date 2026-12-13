# Layout and navigation

## Window and pane rules

Use Android `WindowSizeClass` with width breakpoints at 600dp and 840dp and
compact height below 480dp. Choose pane structure from the application window
before the IME opens. Use one pane in narrow or short windows and two panes at
840dp wide and 480dp high or above. In two panes, the list is 320dp wide,
increasing to 344dp at 1100dp. Separate panes with a 1dp divider.

- In one pane, opening a chat replaces the list. In two panes, keep the same
  list on the start side, highlight the selected chat, and show the current
  conversation or a new chat on the detail side.
- At a resize boundary, keep the current conversation, scroll anchor, draft,
  filter, expanded Projects, and focus. Widening while on the list opens new
  chat beside it. Narrowing with a conversation open shows that conversation.
- Extend the page background to the window edges. Apply system bar, cutout,
  keyboard, and gesture insets to content and actions. Keep the pane count
  when the keyboard opens or closes. Panes share the bottom baseline after
  IME avoidance. Compose text, attachments, and adjacent controls move with
  Android's reported inset animation. See [short conversation windows](../features/composer.md#short-windows-and-keyboard).
- Phones, tablets, split-screen and continuous foldable windows use the same
  size rules. Use action and placement rules from the owning feature at
  compact height and large text sizes.

[Android window size classes](https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes)

## App bars

Use the small Material 3 `TopAppBar` with a 64dp baseline height, excluding
system insets. Use 12dp standard horizontal page padding. The home toolbar uses
8dp below 360dp in a phone window, 10dp in the 320dp list pane, and 16dp in a
wider single pane. Use the default `TopAppBar` `titleLarge` (22/28sp, weight 400) for Settings, For You, tool, preview, and full-code titles; conversation
titles use the documented compact 18/24sp (`Medium`, weight 500, `0sp`
tracking) exception in [conversation](../features/conversation.md#transcript-and-app-bar). A
standalone `IconButton` has a 48 × 48dp minimum target with a
centered 40dp visible and interactive state layer. Separate adjacent toolbar
actions by 4dp. See [home search](../features/inbox.md#home-toolbar) and
[update entry](../features/app-updates.md#entry-and-presentation).

## Full-screen entry screens

Sign-in, verification, workspace preparation and selection, no workspace,
access recovery, signing out, and required updates share the entry layout.
Measure from system safe bounds. Use the compact layout below 480dp of
pre-IME window height.

| Element         | Specification                                                                                                                                                                                                                                                                                                                                                                                            |
| --------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Column          | Center the brand, heading, explanation, and main action on a common axis. Cap content at 360dp and leave 18dp on each side when usable width is under 396dp. Brand top offset is 8% of window height clamped to 32–80dp, or 12dp at compact height. Group spacing and bottom padding are 24dp, or 12dp at compact height.                                                                                |
| Brand           | Transparent `#FFA500` Okou vector, preserving its original frame and silhouette. Standard layout stacks a 64dp mark and `headlineLarge` name (32/40sp), 12dp apart. Compact layout uses a 40dp mark beside a `titleLarge` name (22/28sp), 8dp apart in a row at least 48dp high. The mark is decorative and TalkBack reads the name once.                                                                |
| Titles and body | Okou title uses `headlineMedium` (28/36sp) at weight 600 (`SemiBold`), or `titleLarge` (22/28sp) at weight 600 in compact height. Description and status use `bodyMedium` (14/20sp), 8dp below the title. Wrap at the system font size, scroll the body as needed, and keep the main action reachable. Required update pins the main action at the bottom.                                               |
| Theme           | `Background` page, `OnBackground` brand text and title, `OnSurfaceVariant` description and temporary state, `Error` with text for semantic errors. Workspace list uses the default Settings group (`SurfaceContainerLow`, 1dp `OutlineVariant` boundary and dividers, and 16dp corners).                                                                                                                 |
| Actions         | Use full-width filled Material 3 `Button` with its default pill shape, `Primary` container, and `OnPrimary` label. Use `labelLarge` (14/20sp) and at least 48dp touch height. Secondary checks and sign-out use `TextButton`, 8dp apart, wrapping if necessary. The disabled workspace check uses `TextButton` defaults and disabled access check uses `Button` defaults. Keep progress copy below both. |
| Waiting         | While preparing the workspace or signing out, show a 20dp indeterminate Material 3 circular indicator after 250ms. Reserve equal space on both sides of the title to preserve centering. Use a static arc at reduced motion. Workspace check status is 8dp below the operation group.                                                                                                                    |

Use SDK defaults for Clerk steps and fields. Use Android's launch, Back, and
IME transitions. In-window entry steps keep their alignment without additional
translation. Announce the current step and material status changes.

## External links

Use Custom Tabs (`openWebLink`) for web transitions from the app, including
conversation links and action cards, provider and platform authorization,
account management, Claude terms, and workspace setup on Web. Preserve the
destination and its parameters. Android resolves App Links and can open
a full browser when Custom Tabs are unavailable. The browser owns page
loading and errors. Verify authorization outcomes against the original attempt.

The website artifact preview's explicit `Open in browser` action hands off
the published site to the system browser.

Conversation email links use Android's `ACTION_SENDTO` with the `mailto:`
destination. If Android cannot open an email app, show
`Couldn’t open an email app.` in the originating conversation Snackbar.

If Android cannot launch the link, use the
[shared browser error copy](state-and-feedback.md#error-copy-and-formatting).
Show it in the [originating Snackbar](state-and-feedback.md#snackbar-and-undo)
in conversations, Settings (including child pages), and artifact previews.
The full-screen workspace setup and connector authorization panel have no
Snackbar host. Show the message in their existing operation status area
using the `Error` role. Android product feedback does not use Toasts.

## Back and restoration

Use system Back and predictive back. The IME, text selection, and topmost
popover, panel, or system surface take precedence over page navigation. With
those dismissed, take the user back to the source of the current destination.
The toolbar Back action has the same page target. Back from the workspace root
leaves the app. Keep screen edge gestures available to Android.

| Source                         | What Back restores                                                                                                                                                                          |
| ------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat list                      | Workspace, filter, expanded Projects, list position, and available source focus                                                                                                             |
| Workspace search hub           | Query, category, secondary filter, scroll position, and row focus. Direct chat opening in a wide window follows the [workspace search return rule](../features/inbox.md#workspace-search).  |
| Find in conversation           | Query, result position, and focus after revisiting a hit. Leaving Find restores the chat, draft, and reading anchor.                                                                        |
| Tool details and editors       | Completing editing, authorization, or preview returns to the omnibox hub (preserving query, category, secondary filter, and scroll) or to the contextual origin (chat, resources, or rule). |
| Settings                       | Child page returns to Settings. Leaving Settings restores the previous chat, new draft, or list.                                                                                            |
| Preview or system confirmation | Restore the source control or a surviving control in the same scope.                                                                                                                        |

On reopening, restore the conversation, new-chat draft, or Settings page the
user left. If the previous chat is unavailable, explain the reason and return
to the list. A notification or chat link opens the target workspace and chat
and applies its message target. A notification dismisses transient panels even
when its target is the open chat. A system share dismisses transient panels
and opens the active workspace's New Chat draft in the main task. When either
entry hides an in-progress authorization panel, keep verification attached to
the original request and accessible from its source.
Back on a phone returns to that workspace's list, and Back from workspace root
returns to the originating app. An unavailable target explains the failure and
retains Back.

[Predictive back](https://developer.android.com/design/ui/mobile/guides/patterns/predictive-back)

### Adaptive panel Back

In Chat Options and batch mail review, system Back from a child level
previews its parent within the same panel. This applies to the phone bottom
sheet, centered dialog and short-window full-screen dialog. The keyboard has
first claim on Back. Cancel a drag to keep the current level, scroll,
selection and focus. Complete the drag to return one level and restore the
originating control. If the active level changes during the drag, discard
the gesture. At the root, Back uses the native modal dismissal path and any
discard confirmation. A write lock keeps the panel open.
See [adaptive panel motion](components.md#adaptive-panel-transitions).

### Primary page transitions

On a phone, the chat list and search hub push to a conversation, New Chat,
For You, or a selected search detail and pop back to their source. The
workspace pushes to Settings in either pane layout. Settings uses the same
motion for its child pages, including the Feature Switches page under
Developer Options. Each destination moves with its own toolbar in one
clipped viewport. Only the destination can take input, handle Back, expose
accessibility controls, or present feedback during the transition.

Home and Workspace Search keep their shared toolbar and fade-through. Wide
workspace panes reflow directly and keep the start pane steady when changing
the selected chat or tool. Resizing and promoting the first-send draft to a
conversation update in place. With animations disabled, show the destination
immediately and preserve the same focus, query, scroll and draft behavior.

On a phone, swiping Back from a conversation opened from the list, New Chat,
For You, or a selected search artifact, connector, or workflow reveals the
source pane. From Chat Options, the contextual connector directory pushes
over the conversation or new-chat draft and pops back to it. Swiping Back
from the directory previews that origin with the same page gesture. The
gesture also previews the parent of a Settings page or the workspace behind
Settings.

Within the detail pane, predictive Back returns from Chat resources,
Full-screen code, an inline artifact, and Find results to the conversation.
It also returns from a resource preview to the resource list, from a document
image sequence to the document, and from a chat detour to its originating
chat, For You, artifact, or recovery source. Direct workflow and connector
details preview their source. Connector permissions without pending changes
preview Connector Detail, or return to the Chat Options entry when opened
directly. A clean workflow editor previews its detail page, and a chat
started from a direct workflow can preview that workflow on return.
In a wide layout, clip detail motion to the detail pane and keep the start
pane stationary. Closing expanded Full Code finishes its exit across the
window as the split layout returns. Wide For You and search detail deselection
keep their existing Back behavior on release.

The workspace, its detail and expanded-code panes, Settings, tool subpages
and artifact viewers reveal the live source during predictive Back.
Keep the revealed page out of input, keyboard navigation and accessibility.
Only the current page can handle Back. Show available content during the
gesture, but wait until it commits to load a hosted presentation, prepare
media, or fetch a mail batch for the revealed page.

If a resource list gains another page while a file is open, dragging Back
shows the loaded rows. Cancelling keeps the file open without fetching that
page. Once Back commits, resume paging when the last loaded row is visible.
Use only cached thumbnails and video posters on a page revealed by Back.
If a poster failed to load before opening its source chat, cancelling Back
must not retry it. Returning to the video resumes normal loading.

Follow a link from chat A to chat B and drag Back. Show A's available
messages from the current workspace cache, or the normal conversation
frame if they have been evicted. If a background check removes A's history
during the gesture because access was lost, immediately remove A's messages
and cached resources from the preview, even if A is still listed. Keep B
selected and keep previews known to belong to other chats. Cancelling
must not refresh A or mark it read. Commit to resume A and its normal refresh.
If the link started in A's resources, opening and closing B's resources
must leave A's cached rows and document available during Back. Reveal the
original selection without switching catalogs or starting another read.
When the cached content is gone, keep the page frame until Back commits.
Use the known media type even if the catalog listed a video as a generic file.
If A is hidden or removed while dragging Back from B, dismiss the preview
of A, including its resources or inline artifact. Keep B selected when the
gesture ends. A fresh Back handles the unavailable chat on release.

From a document image, reveal the document at its reading position, even
in a mixed gallery. Pause video when the drag starts and keep its surface
inside the moving pane. Only a resumed, interactive page may activate
hosted web content. Keep the current page interactive until the gesture
completes. On release, finish from the current position.
On cancellation, return to the original position with the same content,
focus and scroll state. Retire the gesture and its rewind when either route
changes or the active page is covered. A page revealed again handles a fresh
Back action.

When Workspace Search owns Back, contract the toolbar and reveal Home as the
gesture progresses. Compose Home live on demand, including after reopening
or a layout or appearance change. Keep Home hidden from accessibility and
input until the gesture commits. Cancelling keeps the search field, selection,
query and result position. Completing closes Search using the same return behavior
as its toolbar Back button. In a wide layout Search keeps this priority when
Conversation Find shows results or a selected match. Returning from a selected
Find match to results, same-chat anchor jumps, share selection, and the
composer's workflow picker keep their Back behavior on release. A dirty
workflow editor asks to discard changes on release. A workflow write or
handoff keeps its existing Back guard. Connector permissions with pending
changes ask to discard on release. While saving, Back keeps the page open.
These guarded actions show no page preview.
The IME, menus, dialogs, full-screen image viewer and sheets, including
Personal Instructions, take precedence. IME insets
pause the page preview. Once Android delivers Back to the page, complete the
navigation even if insets from the previous window are still present. At zero
animation scale, apply the same Back action immediately on completion.

## Stable layout and gestures

- Keep the same scroll container and visible anchor when data refreshes. For
  prepend pagination use a stable message ID and its current viewport offset.
  Skeletons, empty and failure states, and resolved content share the same
  content region. Loading and Snackbar overlays leave the scroll range intact.
- Measure a variable panel from its normal content, current window and font.
  Queue and reference-search panels keep the frame measured when opened.
  Align short and empty results to the body start and scroll excess inside.
  Reduce an illustration first when the available space shrinks.
- When the user adds attachments, expands Projects, changes a filter, or
  resizes, move only the affected region. Preserve reachable controls, focus,
  and reading anchor. Apply reduced motion as defined in [components](components.md#motion).
- During a drag or predictive Back, keep moving content continuous and clip it
  to the same viewport. Keep adjacent items or same-size placeholders present.
  Reversing follows the same path. Complete or cancel from the current offset.
  Check tracking, target availability, and commitment separately.

## Foldable research

Continuous-window behavior above is the approved implementation scope. The
hinge and half-fold layouts below are a research reference for a future native
implementation and acceptance pass.

Use Android's `FoldingFeature` bounds, orientation, occlusion, and separating
state to identify available continuous areas. A separating zero-width fold
still defines a boundary. Keep controls and overlays within their originating
area and outside the obstruction.

- Book posture or a vertical divider can separate list and detail at the
  reported divider with at least 320dp for the list, 360dp for details, and
  480dp of height. Otherwise use one continuous area that fits the current
  page. Without a current page, prefer the wider area, then the start side.
- Tabletop or a horizontal divider can place conversation bar, messages, and
  read jump above and the composer and controls below. The research thresholds
  after system insets and before IME are 240dp above, 160dp below and 320dp of
  continuous width on both. If the keyboard leaves less than a complete
  action row, use the scrollable short-window input in one area.
- Keep search and its results together. In book posture a chat, workflow,
  connector, or artifact result from the omnibox hub can use the detail side,
  and pane previews can expand across the area. Keep Find and conversation
  resources within their pane. In tabletop, show one tool page at
  a time. Keep settings, entry screens and required updates within one area.
- Preserve selection, cursor, focus, draft, attachments, and the reading
  anchor through folds and rotation. A chat already at the bottom keeps
  following. For future acceptance exercise asymmetry, zero-width folds,
  and large text using a device or supported posture simulation.

[Android foldables](https://developer.android.com/develop/adaptive-apps/guides/foldables/learn-about-foldables)
