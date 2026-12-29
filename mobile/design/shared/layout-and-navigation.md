# Layout and navigation

Both platforms share Okou's mobile screen hierarchy, full-screen entry layout,
external link routing, scroll-anchor stability, and state restoration rules,
while each uses its native windowing, navigation chrome, and gestures.

## Window and pane rules

Extend page backgrounds edge-to-edge and apply system bar, safe-area, cutout,
keyboard, and gesture insets to content and actions. Across layout changes and
returns, preserve the active conversation, scroll anchor, draft, filter,
expanded Projects, and focus. Keep edge gestures unobstructed, center reading
columns on wide screens, and coordinate keyboard avoidance smoothly.

- **Android:**
  - `WindowSizeClass` breakpoints at `600dp` and `840dp` width and `< 480dp`
    compact height (evaluated **before IME opens**): one pane in narrow or
    compact-height windows; two panes at `>= 840dp` wide and `>= 480dp` high
    (`320dp` list pane, `344dp` at `>= 1100dp`, `1dp` `OutlineVariant` divider).
  - **Content width caps:** `720dp` for Inbox, Workspace Search, tool catalogs
    and details, Settings, and Find messages; `760dp` for conversations and the
    composer; `768dp` for conversation resources and reading artifact previews.
    Detail bodies use `20dp` horizontal insets in one pane and `32dp` in two
    panes.
  - Opening a chat replaces the list in one pane and highlights the active chat
    beside the detail pane in two panes. Widening from the list opens New Chat
    beside it; narrowing with an open chat keeps it visible. Keep pane count
    stable across IME changes, align both panes to the same bottom baseline, and
    animate input controls with system IME insets across phones, tablets,
    split-screen, and foldables.
- **iOS:**
  - iPad follows all four orientations using full available space with minimal
    window controls above the header. Compact windows stack list and chat;
    regular iPad windows let the system manage two columns (`320pt` preferred
    sidebar, `420pt` reserved detail). Regular iPhone windows with room for
    `320pt` + `420pt` after safe areas show side-by-side panes, preferring a
    stack at accessibility text sizes. Chat titles stay single-line with an
    ellipsis everywhere.
  - Vertical folds divide list and detail at the hinge; horizontal folds keep
    transcript above and editing below. Resizing preserves selection (active
    chat or For You) and never selects an unread row to fill an empty detail
    pane.
  - **Readable width caps:** `440pt` for entry screens, For You, Computers, and
    Share; `760pt` for the conversation transcript.
  - Retain both page hosts across navigation so drafts and scroll state survive;
    the sidebar observes container safe areas only so the chat keyboard never
    lifts it.

## App bars

Inbox and conversation headers float over scrolling content with no bar
background or divider, and grouped Settings/sheet bars sit directly on
`GroupedBackground` without a divider. Content scrolls behind floating top and
bottom bars while standing clear of them at rest.

- **Android:**
  - Small Material 3 `TopAppBar` (`64dp` height excluding insets) with `12dp`
    standard horizontal padding (`8dp` below `360dp` on Home, `10dp` in the
    `320dp` two-pane list, `16dp` in wider single panes); the Inbox header keeps
    this height and padding without a `TopAppBar` container.
  - **Titles & actions:** Default `titleMedium` (`17sp` SemiBold) for Settings,
    details, preview toolbars (middle-truncated file name or originating list
    scope while unknown), and conversation titles; `titleLarge` (`22sp`
    SemiBold) for For You. Standalone `IconButton` controls use `48 × 48dp`
    targets (`40dp` state layer, `4dp` gaps); floating bar controls stand
    `8–12dp` apart. Conversation Back and `⋮` use
    [floating controls](components.md#floating-controls) (title and optional
    Project subtitle between them); Share mode uses a plain bar with Close and a
    divider.
  - **Behind floating bars:** Content extends `32dp` behind floating bars and
    dissolves into the page ground (full where the bar's title ends, clear
    `16dp` past the bar; clear at rest, no blur).
- **iOS:**
  - Native navigation bars (`44pt` targets, Lucide `chevron-left` Back). Place
    close (`x`) consistently at the trailing end after screen-specific actions
    on every sheet and full-screen viewer; system pickers keep native chrome.
  - **Conversation bar:** Titleless (leading circular sidebar toggle, trailing
    `•••` titled with the chat name; selected sidebar row names the open chat).
    On a flat display, honor a vertical bar preference by stacking controls at
    the preferred edge clear of the camera; on a partially open display, reserve
    a horizontal row above the transcript. Omit the sidebar toggle when a fold
    fixes the list; keep sharing counts horizontal.
  - **Behind floating bars:** Native `.soft` progressive top scroll-edge blur
    (constrained to the status bar band in chat via content insets so text under
    glass controls stays sharp; sidebar workspace name fades as rows scroll
    under it), bottom scroll edge hidden everywhere, and solid hard top edge on
    Search.

## Full-screen entry screens

Workspace preparation and selection, empty workspace access, access recovery,
signing out, and Android required updates share a leading-aligned entry shell
(sign-in's bespoke wordmark layout lives in the Workspace chapter):

| Element | Shared specification |
| --- | --- |
| Page | `Background` edge-to-edge, `24` insets, content centered vertically below the brand and capped at `440` wide. |
| Brand | `96`-wide OKOU wordmark in `OnBackground` at top leading edge (wrapped in a `>= 44pt` `Okou home` link on iOS). |
| Titles & body | Title 2 SemiBold (`22`) over `Subheadline` (`15`) `OnSurfaceVariant`, `20` apart; scrolls when text scales up. |
| Actions | Full-width, `52` tall (`14` corners), with inline status/error feedback reserved beside or below actions. |
| Load failure | `52` round mark (`user-round-x`) over heading, muted explanation, and recovery actions. |

Additional verification and recovery steps use the sign-in SDK's native fields,
transitions, and Back/IME behavior, announcing step and material status changes.

- **Android compact height (`< 480dp` pre-IME):** `12dp` vertical insets,
  content starting `>= 16dp` below the `48dp` brand row (instead of `116dp`, or
  `48dp` with a pinned bottom action). TalkBack reads the wordmark once as the
  app name; loading steps reveal a `20dp` indeterminate indicator after `250ms`
  (static arc at reduced motion).
- **iOS** uses the shared entry shell on recovery and selection screens.

## External links

External web transitions—third-party links, external action cards, provider
OAuth, terms/debug links, and `Open in browser` actions—open in the platform's
browser or in-app browser sheet rather than hijacking navigation. Preserve URLs
and parameters, let the browser own loading/errors, route `mailto:` to system
mail, verify provider OAuth outcomes against the original attempt on return, and
route same-origin chat links in-app with a clear error if unavailable.

- **Android:** Opens web links in Custom Tabs (App Links first, full browser
  fallback) and `mailto:` via system email intent (`Couldn’t open an email app.`
  in the originating conversation Snackbar if unavailable). Browser launch
  failures show `Couldn’t open a browser.`
  ([error copy](state-and-feedback.md#error-copy-and-formatting)) in the
  originating Snackbar for chats, Settings, and previews, or inline in `Error`
  on entry screens and the connector authorization panel.
- **iOS:** Opens ordinary web links and connector OAuth in the default browser,
  embedded flows (such as Cloud Browser live viewers) in Safari view controller,
  sign-in OAuth in native web authentication session, and `mailto:` via system
  URL handling. Intercepts same-origin chat links in-app (`Unable to open chat`
  alert on failure). Hosted previews run in isolated non-authenticated web views
  handing external links to the system browser.

### Authenticated first-party in-app WebView

Generated hosted sites and presentations on `*.okou.app` are distinct origins
and always stay outside any authenticated first-party web session on both
platforms.

- **Android:**
  - Signed-in first-party destinations (Cloud Browser, billing, computer
    management, shared conversation pages) open in a transient full-screen
    authenticated WebView above the workspace when isolated WebView profiles are
    supported, falling back directly to [External links](#external-links)
    otherwise; process death returns to the underlying native screen.
  - Keep web storage isolated from hosted previews and clear it on sign-out,
    account reset, access loss, or active role/permission change. Restrict
    in-view navigation to Okou's first-party origin without Web sign-in/sign-up
    forms (external links/popups → Custom Tabs; `mailto:` → email apps). Show
    the shared load failure with manual `Try again` on transfer, auth redirect,
    network/TLS, or renderer errors.
  - Pass only eligible external-provider documents in selection order (empty
    qualifying selection cancels cleanly). Use small `TopAppBar` (`x` close,
    title defaulting to `Okou`, `⋮` with `Open in browser`), overlay
    `LinearProgressIndicator`, theme-matched background, IME resizing, and Back
    `IME → web history → close`. Close immediately on sign-out, workspace
    switch, access loss, role/permission change, or required update. See
    [Authenticated In-App WebView](../../../docs/android/android-development.md#authenticated-in-app-webview).
- **iOS:** Opens first-party web pages (`Open Okou on web`, `Open on Web`,
  account security) in the system browser and Cloud Browser live viewers in an
  in-app Safari view controller that refreshes session state on dismissal.

## Back and restoration

Preserve workspace, filter, expanded Projects, scroll position, active chat,
draft, and reading anchor across navigation and reopen (explaining and returning
to the list if a restored chat becomes inaccessible). Deep links, notifications,
system shares, and quick entries dismiss transient panels and route to their
target (keeping covered in-progress authorization verification attached to its
original attempt). Returning inside a multi-level panel steps back one level
while active write locks hold the panel open.

- **Android:** Honors system and predictive Back (`IME → text selection →
  topmost menu/dialog/sheet/overlay → in-app page navigation`; toolbar Back
  matches system Back; Back from workspace root leaves the app). Returning to
  any originating list, search/Find hub, parent Settings page, conversation, or
  trigger restores query, filters, scroll, draft/anchor, and keyboard/D-pad
  [focus restoration](components.md#press-hover-focus-and-selection). In nested
  adaptive panels, Back steps out one level after IME/discard guards; at root,
  header Back matches system Back, drag-down, and scrim tap (keeping native
  predictive sheet dismissal when unguarded).
- **iOS:** Native Back (`chevron-left`), interactive right-swipe pop from Chat
  or For You to Sidebar (leading-edge-only on For You cards; disabled while a
  card action is busy), and VoiceOver escape from sidebar to chat. Horizontal
  scrollers (code blocks, tables) stay clear of the leading edge. Return
  releases keyboard focus before exit; a cancelled swipe restores editor and
  selection, while a completed swipe leaves the list footer ready for input.

### Back stack and live predictive previews

- **Android:** Phones push from list/search to chats, New Chat, For You, or
  details; Settings and child pages push in both pane layouts. Detail panes keep
  a multi-entry stack (preserving cyclic routes by stack position and failing
  closed if a source thread becomes unavailable). Physical edge-swipe predictive
  Back reveals the **live** underlying destination (non-interactive and hidden
  from input/focus/accessibility until commit), showing cached content/posters
  while deferring new remote fetches, media preparation, or retries until
  commit, and pausing active video clipped to the moving pane. Guarded/busy
  routes (dirty editors, pending permission edits, write locks, selection modes,
  same-chat anchor jumps, open IME) handle Back on release without a slide
  preview.
- **iOS:** iPad lets the system transition columns (expanded sidebar selection
  replaces detail in place). iPhone and compact iPad use native push/pop and a
  single interactive pop gesture revealing retained page hosts (crossfading
  under Reduce Motion) and reversing cleanly on cancel.

See [Motion](motion.md) for slide-over, parallax, and reduced-motion rules.

## Stable layout and gestures

- **Anchor stability:** Keep one scroll container and visible anchor on refresh
  (stable message ID + viewport offset). Skeletons, empty/error states, and
  content share bounds; progress bars and floating feedback overlay without
  shifting scroll ranges.
- **Variable panels:** Measure variable panels from normal content at current
  window and font scale, retaining frame while open; align short/empty results
  to body start, scroll overflow internally, and shrink decorative illustrations
  first when space tightens.
- **Localized reflow & gesture continuity:** Adding attachments, expanding
  Projects, changing filters, or resizing reflows only the affected region while
  preserving anchor and focus. Keep moving content continuous and clipped to its
  viewport during drags and interactive pops, keeping neighbors or equal-size
  placeholders present and reversing cleanly from the current offset.
