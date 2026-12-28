# Layout and navigation

Both Android and iOS share Okou's mobile screen hierarchy, full-screen entry
layout, external link routing, scroll-anchor stability, and state restoration
rules, while each platform uses its native windowing, navigation chrome, and
gesture mechanics.

## Window and pane rules

Extend page backgrounds edge-to-edge and apply system bar, safe-area, display
cutout, keyboard, and system gesture insets to content and actions. Across
layout changes and navigation returns, preserve the active conversation, scroll
anchor, draft, filter, expanded Projects, and focus. Keep system edge gestures
unobstructed, keep the active reading column centered within comfortable
readable widths on wide screens, and coordinate keyboard avoidance smoothly
with input controls and navigation transitions.

- **Android:**
  - Uses Android `WindowSizeClass` with width breakpoints at `600dp` and
    `840dp` and compact height below `480dp`. Determine pane structure from the
    application window **before the IME opens**: use one pane in narrow or
    compact-height windows, and two panes at `>= 840dp` wide and `>= 480dp`
    high. In two panes, the list pane is `320dp` wide (`344dp` at `>= 1100dp`),
    separated from the detail pane by a `1dp` `OutlineVariant` divider.
  - In one pane, opening a chat replaces the list. In two panes, keep the list
    visible on the start side with the active chat highlighted, and show the
    conversation or New Chat on the detail side.
  - Widening from the list opens New Chat beside it; narrowing with a
    conversation open keeps that conversation visible.
  - Keep pane count stable while the keyboard opens or closes, align both panes
    to the same bottom baseline after IME avoidance, and move input controls
    smoothly with system IME inset animation. See
    [short conversation windows](../features/composer.md#short-windows-and-keyboard).
  - Phones, tablets, split-screen, and continuous foldable windows follow these
    same size rules.
- **iOS:**
  - iPad follows all four system orientations. Use the current window's
    available space throughout rotation and resizing. Use minimal window
    controls above the app header so the leading button stays aligned with
    its column. Compact windows keep the list and conversation on one navigation
    stack. In regular iPad windows let the system arrange, resize and toggle
    the two columns. Prefer a 320pt sidebar and reserve 420pt for the detail.
    Keep the selected chat or For You active across window changes.
  - On iPhone, regular windows with room for a 320pt list and at least 420pt
    of chat after safe areas and controls show them side by side. Accessibility
    text sizes prefer a stack.
  - In all layouts, chat titles stay on one line and end with an ellipsis
    when they overflow.
  - A vertical fold separates the list and detail at the system division.
    A horizontal fold keeps the transcript above the fold and editing below.
    Resizing preserves the current selection. Never select an unread row
    just to fill an empty detail pane.
  - On wider screens (such as iPad), reading content centers within readable
    width caps (`440pt` for entry screens, For You, Computers, and Share;
    `760pt` for the conversation transcript).
  - Retain both page hosts across navigation so drafts and scroll state survive
    transitions. The sidebar host observes container safe areas only so the
    chat's keyboard never lifts the sidebar list or footer while navigating.

## App bars

Inbox/Sidebar has no traditional top bar background or divider: its header
holds the workspace switcher at the start and a floating trailing capsule for
the list menu (joined by `Back to chat` on Android phones), while account/Settings,
`New Message`, and search sit in a thumb-reach bottom bar
([Inbox](../features/inbox.md#home-toolbar)). Conversation
headers float over the transcript with no bar background or divider, and
grouped Settings/sheet bars sit directly on `GroupedBackground` with no
divider. Content scrolls behind floating top and bottom bars while standing
clear of them at rest.

- **Android:**
  - Uses the small Material 3 `TopAppBar` (`64dp` baseline height excluding
    system insets) with `12dp` standard horizontal page padding (`8dp` below
    `360dp` phone width on Home, `10dp` in the `320dp` two-pane list, and
    `16dp` in wider single panes). The Inbox header keeps this same baseline
    height and horizontal padding without a `TopAppBar` container.
  - **Titles:** Default `titleMedium` (`17sp` SemiBold) for Settings, tool
    details, Full Code, media/preview toolbars (showing the open file's name,
    middle-truncated, or the originating list scope while unknown per
    [Artifacts](../features/artifacts.md#preview-framing-and-containers)), and
    [conversation titles](../features/conversation.md#transcript-and-app-bar);
    `titleLarge` (`22sp` SemiBold, `Title 2`) for the For You header.
  - **Actions:** Standalone `IconButton` controls use a `48 × 48dp` minimum
    touch target with a centered `40dp` visual state layer and `4dp` gaps
    between adjacent toolbar actions. Floating controls in the Inbox header and
    bottom bar stand `8–12dp` apart.
  - **Conversation bar:** Back and the `⋮` overflow are
    [floating controls](components.md#floating-controls) over the transcript,
    with no divider under the bar; the title and optional Project subtitle sit
    between them. Share mode keeps a plain bar with Close and a divider
    ([Conversation](../features/conversation.md#transcript-and-app-bar)).
  - **Behind floating bars:** The Inbox header, chat header, and composer have
    no ground of their own. The list runs on for `32dp` behind them and
    dissolves into the page's ground on a smooth curve: full where the bar's
    title ends, clear `16dp` past the bar. At rest its ends stand clear of the
    bar and nothing veils them. There is no blur.
- **iOS:**
  - Uses native navigation bars (`44pt` toolbar action targets) with Lucide
    `chevron-left` as the navigation back indicator.
  - Places the close button (`x`) consistently at the trailing end of the
    toolbar, after screen-specific actions, on every sheet and full-screen
    viewer (never on the leading/cancellation side); system pickers retain
    their native chrome.
  - **Conversation bar:** Carries no title—the circular sidebar menu button
    sits at the leading edge and the `•••` chat menu sits at the trailing edge
    (the selected sidebar row names the open chat, and the `•••` menu is titled
    with the chat). On a flat display, honor a vertical bar preference by
    stacking those same controls at the preferred edge, clear of the camera.
    On a partially open display, reserve a horizontal row above the transcript
    for the controls. Omit the list toggle when the fold fixes the list in
    place. Keep the sharing count horizontal.
  - **Behind floating bars:** Uses the native `.soft` progressive top
    scroll-edge blur (limited to the status bar band via content insets in the
    chat transcript so text under the header's glass controls stays sharp; the
    sidebar workspace name fades out when rows scroll under the header) with
    the bottom scroll edge hidden everywhere. Search uses a solid hard top
    scroll edge so results end cleanly under its header.

## Full-screen entry screens

Workspace preparation and selection, empty workspace access, access recovery,
signing out, and Android required updates share one leading-aligned full-screen
entry layout so the brand stays anchored from one step to the next (for the
first-party sign-in and verification screens' `76`/`60` wordmark and `Title`
`28` heading hierarchy, see [Workspace — Sign-in](../features/workspace.md#sign-in)):

| Element         | Shared specification                                                                                                                                      |
| --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Page            | `Background` edge-to-edge, `24` page insets, content centered vertically below the brand and capped at the `440` readable width.                          |
| Brand           | The OKOU wordmark, `96` wide in `OnBackground`, at the top leading edge.                                                                                  |
| Titles and body | Title 2 SemiBold (`22`) over `Subheadline` (`15`) `OnSurfaceVariant`, `20` apart. The page scrolls when text scales up.                                   |
| Actions         | Full-width, `52` tall (`14` corners), with inline status/error feedback reserved beside or below the actions.                                             |
| Load failure    | The shared `52` round mark (`user-round-x`) over the failure heading, muted explanation, and recovery actions.                                            |

Additional authentication verification and recovery steps use the sign-in SDK's
native fields, transitions, and platform Back/IME behavior. Announce step
changes and material status updates to assistive technologies.

- **Android:**
  - Switches to a compact layout when pre-IME window height is below `480dp`
    (`12dp` vertical insets; content starts at least `16dp` under the `48dp`
    brand row instead of `116dp`, or `48dp` when a bottom action is pinned).
    TalkBack reads the wordmark once as the app's name.
  - Each invitation and workspace is its own neutral tonal provider-style
    button (`TonalFill`, `14dp` corners, `>= 52dp` tall, `12dp` apart): `32dp`
    logo, then `Join <name>` for an invitation, or the name and a `16dp`
    chevron for a workspace. Only `Create workspace` (without a workspace),
    initialization-failure `Try again`, and the required update's commit are
    amber; the rest are tonal.
  - Shows a `20dp` indeterminate indicator after `250ms` (static arc at reduced
    motion) following the title on checking/loading entry steps; initial session
    restoration instead renders the centered `56dp` textured loading mark on
    `Background` with no wordmark and no delay (TalkBack announces `Restoring
    your session…`).
  - Load failure shows `Couldn’t load your session or workspace`, plus `Trying
    again automatically. Check your connection.` while the read retries.
- **iOS:**
  - Non-sign-in entry/recovery pages place the `96pt` wordmark in a `>= 44pt`
    leading link (`Okou home`) above vertically centered content inside `440pt`
    readable width. First-party sign-in uses a `76pt` leading wordmark above a
    centered `64pt` brand symbol and `Title` (`28pt` SemiBold) heading (`60pt`
    centered wordmark on follow-up steps), combining providers—Apple first (when
    offered, via native Sign in with Apple), then Google, Microsoft, and Slack
    with bundled `20pt` marks—`"or"`, the email field, and one unified
    `Continue` transfer flow (sign-in or sign-up); extra verification or
    recovery hands off to the sign-in SDK flow.
  - Restoring shows `Restoring your session…` immediately; load failure shows
    `Unable to sign in` with `Try again` (primary amber) and `Open Okou on the
    web` (secondary outline). Required updates present a centered
    non-dismissible empty-state view (`download` glyph on the `52pt` circle,
    compact primary CTA, no wordmark).

## External links

External web transitions—including third-party conversation, document, PDF, and
mail links, external action cards, provider authorization, terms links, debug
run links, and hosted website or presentation `Open in browser` actions—open in
the platform's browser or in-app browser sheet rather than hijacking app
navigation. Preserve the destination URL and parameters, let the browser own
loading and page errors, route `mailto:` links to the system mail handler, and
always verify provider authorization outcomes against the original attempt on
return. Same-origin chat links route in-app and explain clearly if the target
chat is unavailable.

- **Android:**
  - Opens external web links in Android Custom Tabs (resolving App Links and
    falling back to a full browser when Custom Tabs are unavailable).
  - **Email links:** Opens `mailto:` via Android's email send-to intent; if no
    email app is available, shows `Couldn’t open an email app.` in the
    originating conversation Snackbar.
  - **Launch failures:** If Android cannot open a browser link, shows
    `Couldn’t open a browser.`
    ([shared error copy](state-and-feedback.md#error-copy-and-formatting)) in
    the originating Snackbar for conversations, Settings (including child
    pages), and previews. On full-screen entry screens and the connector
    authorization panel (which have no Snackbar host), displays the message
    inline in their operation status area using `Error`. Android product UI
    never uses Toasts.
- **iOS:**
  - Opens ordinary external links and connector OAuth handoffs in the user's
    default browser outside Okou; uses an in-app Safari view controller where
    an embedded browser session belongs in flow (such as Cloud Browser live
    viewers) and the native web authentication session for sign-in OAuth.
  - Intercepts same-origin chat links to route in-app, showing an `Unable to
    open chat` alert when a chat link cannot open.
  - Opens `mailto:` links via system URL handling. Hosted artifact previews run
    in isolated non-authenticated web views that hand external links off to the
    system browser.

### Authenticated first-party in-app WebView

Generated hosted sites and presentations on `*.okou.app` are distinct origins
and always stay outside any authenticated first-party web session on both
platforms.

- **Android:**
  - First-party Okou web destinations that rely on the signed-in Okou session
    (such as Cloud Browser sessions, billing pages, computer management pages,
    and shared conversation pages) open in a transient full-screen
    authenticated in-app web view above the workspace whenever the device's
    system WebView supports isolated profiles; otherwise they fall back
    directly to [External links](#external-links) (Custom Tabs). After process
    death, the transient web view does not restore and returns to the
    underlying native screen.
  - **Session isolation & navigation safety:** Isolate web session storage from
    hosted website and presentation previews and clear it on fresh sign-in
    handoff, sign-out, account reset, loss of workspace access or a change to
    the active membership's role or permissions. When reopening after a role
    change, wait for membership confirmation before loading the page. Show
    the same retry action if confirmation fails. A delayed confirmation of
    the same access keeps the reopened page open. Keep in-view navigation strictly on Okou's
    first-party web origin without ever exposing Web sign-in or sign-up forms;
    route external links and popups to Custom Tabs (and `mailto:` to email
    apps). On session transfer failure, auth redirect, network/TLS error, or
    renderer crash, show the shared load-failure state with a manual `Try
    again` reload button.
  - **File selection:** Pass only eligible documents from external providers
    to the page, in selection order. If no documents qualify, treat the
    selection as canceled and let the user choose again.
  - **Chrome & Back:** Use the small Material 3 `TopAppBar` (`x` button, page
    title defaulting to `Okou` when no caller title is supplied, `⋮`
    (`ellipsis-vertical`) overflow menu with `Open in browser` for the allowed
    destination URL), an overlay `LinearProgressIndicator` while loading with
    no layout shift, and a theme-matched background to avoid white flashes.
    Support IME resizing, file choosers, and Back precedence `IME → web history
    → close`. Close immediately on sign-out, workspace switch, loss of access,
    an active role or permission change, or a required update.
  - For WebView profile isolation and implementation constraints, see
    [Authenticated In-App WebView](../../../docs/android/android-development.md#authenticated-in-app-webview).
- **iOS:**
  - Does not host an authenticated first-party in-app web view session:
    first-party web pages (such as `Open Okou on web`, `Open on Web`, and
    account security) open in the system browser, while Cloud Browser live
    viewers open in an in-app Safari view controller that refreshes session
    state on dismissal.

## Back and restoration

Preserve workspace, filter, expanded Projects, scroll position, active
conversation, draft, and reading anchor across navigation and app reopen; if a
restored chat is no longer accessible, explain why and return to the list.
Notification taps, chat links, system shares, and quick-entry deep links
dismiss transient panels and route to their target workspace/chat (or New Chat
draft for system share). If a deep entry covers an in-progress authorization
panel, keep verification attached to the original attempt and reachable from
its source. Returning inside a multi-level modal or sheet moves back one level
and restores focus while active write locks hold the panel open.

- **Android:**
  - Honors system Back and predictive Back everywhere. Dismissal precedence is:
    `IME → text selection → topmost menu, dialog, sheet, or system overlay →
    in-app page navigation`. Toolbar Back (`arrow-left`) matches system Back's
    page target. Back from workspace root leaves the app.

  | Origin                         | What Back restores                                                                                                                                                                |
  | ------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
  | Chat list                      | Workspace, filter, expanded Projects, scroll position, and originating row focus                                                                                                  |
  | Workspace search hub           | Query, category, secondary filter, scroll position, and row focus (following [workspace search return rules](../features/workspace-search.md#navigation-and-return)) |
  | Find in conversation           | Query, match list position, and focus after visiting a hit; exiting Find restores conversation, draft, and reading anchor                                                         |
  | Tool details and editors       | Returns to the omnibox hub (preserving query, category, filter, and scroll) or to the contextual origin (chat, resources, or automation rule)                                     |
  | Settings                       | Child page returns to its parent Settings page; exiting Settings restores the prior chat, draft, or list                                                                          |
  | Preview or system confirmation | Restores the originating control or a surviving control in the same scope                                                                                                         |

  - **Nested adaptive panels:** In multi-level adaptive panels (such as
    `Add to chat` and batch mail review), Back returns one level within the panel and
    restores originating focus (after dismissing IME and honoring any discard
    guard). At the panel root, header Back follows the same discard and write
    guards as system Back, dragging the sheet down, or tapping outside it.
    Keep native Back (including Android 14+ predictive sheet dismissal) when
    unguarded. Return keyboard focus to the trigger once the last modal
    closes and the original window regains focus. Focus already behind
    the modal does not cancel that return. If the trigger is still disabled,
    wait until it is available. Cancel the return if the user moves focus
    to another control while waiting, including within either pane.
- **iOS:**
  - Uses native navigation Back (`chevron-left`), interactive right-swipe pop
    from Chat or For You back to the Sidebar (restricted to the leading edge on
    For You while showing a card, and disabled while a card action is busy),
    and VoiceOver's escape gesture from the sidebar back to the chat.
  - Content that scrolls sideways (code blocks, tables) keeps its pan away from
    the leading edge so horizontal scrolling does not fight the return gesture.
    Return actions release keyboard focus before the page leaves its window.
    A cancelled swipe restores the same editor and selection when navigation
    settles. A completed swipe leaves the list footer ready for input.
  - With a hardware keyboard, `⌘1`–`⌘9` jump to the first nine chats outside
    Projects.

### Back stack and live predictive previews

- **Android:**
  - On phones, the chat list and search hub push to conversations, New Chat,
    For You, or selected tool/artifact details; Settings and its child pages
    push in both single- and two-pane layouts. Within the detail pane, a
    multi-entry back stack supports returning from Conversation Resources, Full
    Code, inline artifacts, Find results, opened Find matches, and cross-chat
    links back to their origin—preserving repeated cyclic routes by stack
    position and failing closed if a source thread becomes unavailable.
  - During a physical edge-swipe predictive Back gesture, reveal the **live**
    underlying destination (keeping the revealed underlay non-interactive and
    hidden from input, keyboard traversal, and accessibility until Back
    commits).
  - **Defer side effects until commit:** Show already available content and
    cached thumbnails/posters during the drag, but wait until Back commits
    before loading hosted presentations, preparing media, fetching another
    resource page, fetching a mail batch, or retrying missing images. Pause
    active video as the drag begins, keeping its surface clipped to the moving
    pane.
  - **Guarded and non-previewed Back actions:** Dirty workflow editors, pending
    connector-permission edits, active write locks, share-selection mode,
    same-chat anchor jumps, and composer workflow pickers handle Back on
    release without a page-slide preview. IME insets pause page previews.
  - **Workspace Search:** When Workspace Search owns Back (including wide
    layouts where Conversation Find is also open), dragging Back smoothly
    shrinks the search field back toward the Inbox header, fading in the
    workspace switcher and list menu over live Home, and cancels back to the
    intact query and selection if released early.
- **iOS:**
  - On iPad, let the system transition between columns. Changing the selection
    in an expanded sidebar replaces the detail without pushing a new page.
  - On iPhone and in compact iPad windows, use native navigation-stack
    push/pop transitions and a single interactive
    pop pan gesture between Sidebar, For You, and Chat, revealing live retained
    page hosts during the drag (crossfading under Reduce Motion) and reversing
    cleanly on cancel without losing drafts or scroll anchors.

See [Motion](motion.md) for the exact page slide-over, parallax, and
reduced-motion rules.

## Stable layout and gestures

- **Anchor stability:** Keep the same scroll container and visible anchor on
  refreshes (using a stable message ID and viewport offset across history
  updates). Skeletons, empty/error states, and resolved content share the same
  content bounds; progress bars and floating feedback overlay without shifting
  scroll ranges.
- **Variable panels:** Measure variable panels (such as Queue and reference
  search) from normal content at the current window and font scale, retaining
  their frame while open. Align short or empty results to body start, scroll
  overflow internally, and shrink decorative illustrations first when vertical
  space tightens.
- **Localized reflow:** Adding attachments, expanding Projects, changing
  filters, or resizing moves only the affected region while keeping controls
  reachable and preserving reading anchor and focus.
- **Gesture continuity:** Keep moving content continuous and clipped to its
  viewport during drags, interactive pops, and predictive Back, keeping
  neighbors or equal-size placeholders present and reversing cleanly from the
  current offset.
