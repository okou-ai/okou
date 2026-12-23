# Layout and navigation

## Window and pane rules

Use Android `WindowSizeClass` with width breakpoints at `600dp` and `840dp` and
compact height below `480dp`. Determine pane structure from the application
window **before the IME opens**: use one pane in narrow or compact-height
windows, and two panes at `>= 840dp` wide and `>= 480dp` high. In two panes,
the list pane is `320dp` wide (`344dp` at `>= 1100dp`), separated from the
detail pane by a `1dp` `OutlineVariant` divider.

- In one pane, opening a chat replaces the list. In two panes, keep the list
  visible on the start side with the active chat highlighted, and show the
  conversation or New Chat on the detail side.
- Across resize boundaries, preserve the active conversation, scroll anchor,
  draft, filter, expanded Projects, and focus. Widening from the list opens New
  Chat beside it; narrowing with a conversation open keeps that conversation
  visible.
- Extend page backgrounds edge-to-edge and apply system bar, display cutout,
  keyboard, and gesture insets to content and actions. Keep pane count stable
  while the keyboard opens or closes, align both panes to the same bottom
  baseline after IME avoidance, and move input controls smoothly with system
  IME inset animation. See
  [short conversation windows](../features/composer.md#short-windows-and-keyboard).
- Phones, tablets, split-screen, and continuous foldable windows follow these
  same size rules.

## App bars

Use the small Material 3 `TopAppBar` (`64dp` baseline height excluding system
insets) with `12dp` standard horizontal page padding (`8dp` below `360dp` phone
width on Home, `10dp` in the `320dp` two-pane list, and `16dp` in wider single
panes).

- **Titles:** Default `titleLarge` for Settings, For You, tool details, and
  Full Code; centered `labelLarge` browsing scope on media/preview toolbars
  ([continuous browsing](../features/artifacts-and-viewers.md#continuous-browsing));
  compact `18/24sp` Medium exception on
  [conversation titles](../features/conversation.md#transcript-and-app-bar).
- **Actions:** Standalone `IconButton` controls use a `48 × 48dp` minimum touch
  target with a centered `40dp` visual state layer and `4dp` gaps between
  adjacent toolbar actions. Floating controls in the Inbox header and bottom
  bar stand `8–12dp` apart.
- **Inbox header:** Home has no `TopAppBar`. Its header row keeps the same
  height and padding but holds only the workspace switcher at the start and the
  floating list menu at the end; Settings and search sit in the thumb-reach
  bottom bar ([Inbox](../features/inbox.md#home-toolbar)).
- **Conversation:** Back and the `⋮` overflow are
  [floating controls](components.md#floating-controls) over the transcript,
  with no divider under the bar; the title stays between them for now, because
  the model picker opens from it. Share mode keeps a plain bar with Close and a
  divider ([Conversation](../features/conversation.md#transcript-and-app-bar)).
- **Grouped pages:** Settings' top bar takes the `GroupedBackground` page
  ground and draws no divider.

## Full-screen entry screens

Restoring a session, sign-in, verification, workspace preparation and selection,
empty workspace access, access recovery, signing out, and required updates share
one layout, iOS `SignInPage` (`EntryPage`): everything is leading-aligned, and the
brand never moves from one page to the next. Switch to the compact layout when
pre-IME window height is below `480dp`.

| Element         | Specification                                                                                                                                                                                                                                                                                                 |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Page            | `Background` edge to edge, `24dp` insets (`12dp` vertical compact), content capped at the readable width. Content stands in the middle of the room under the brand, at least `116dp` from it (`16dp` compact). A page with a pinned action starts its content `48dp` under the brand instead.                    |
| Brand           | The OKOU wordmark (`OkouWordmark`, iOS `SignInWordmark`), `96dp` wide in `OnBackground`, at the top leading edge in a `48dp` row. TalkBack reads it once as the app's name.                                                                                                                                      |
| Titles and body | Title 2 SemiBold (`titleLarge`) over `bodyMedium` `OnSurfaceVariant`, `20dp` apart. The page scrolls when text is scaled.                                                                                                                                                                                       |
| Rows            | Each invitation and workspace is its own neutral outlined button (`OkouProviderButton`: `card` fill, `0.5dp` edge, `14dp` corners, `>= 52dp` tall, `12dp` apart): `32dp` logo, then `Join <name>` for an invitation, or the name and a `16dp` chevron for a workspace.                                               |
| Actions         | Full-width, `52dp` tall. Only `Create workspace` without a workspace and the update's commit are amber; the rest are outlined. Feedback has a line kept for it under the actions.                                                                                                                                |
| Waiting         | A `20dp` indeterminate indicator after `250ms` (static arc at reduced motion), following the title. Restoring shows the brand alone, then `Restoring your session…` after the same delay.                                                                                                                        |
| Load failure    | The shared `52dp` round mark (`user-round-x`) over `Couldn’t load your session or workspace`; while the read is retried, `Trying again automatically. Check your connection.`                                                                                                                                                 |

Authentication steps use the sign-in SDK's native fields, transitions, and
platform Back/IME behavior. Announce step changes and material status updates.

## External links

Open external web transitions from the app in Android Custom Tabs, including
third-party conversation/document/PDF/mail links, external action cards,
provider authorization, terms links, debug run links, and hosted website or
presentation `Open in browser` actions. Preserve the destination URL and
parameters. Android resolves App Links and falls back to a full browser when
Custom Tabs are unavailable; the browser owns loading and page errors. Always
verify authorization outcomes against the original attempt on return.

- **Email links:** Open `mailto:` links via Android's email send-to intent. If
  no email app is available, show `Couldn’t open an email app.` in the
  originating conversation Snackbar.
- **Launch failures:** If Android cannot open a browser link, show
  `Couldn’t open a browser.` ([shared error copy](state-and-feedback.md#error-copy-and-formatting))
  in the originating Snackbar for conversations, Settings (including child
  pages), and previews. On full-screen entry screens and the connector
  authorization panel (which have no Snackbar host), display the message inline
  in their operation status area using `Error`. Android product UI never uses
  Toasts.

### Authenticated first-party in-app WebView

First-party `WEB_ORIGIN` destinations that use the signed-in Okou session
(including Cloud Browser sessions at `/browsers/<threadId>`, Settings
`Manage account on web` at `/?settings=preference`, Okou Cloud Computers
`Manage limit` at `/computers`, workspace plan upgrades at
`/?settings=billing&billingView=plans`, shared conversation artifacts at
`/share/threads/<id>`, and same-origin `WEB_ORIGIN` links in conversations,
documents, local Markdown files, PDFs, or mail review) open in a private
full-screen authenticated WebView activity (`AuthenticatedWebActivity`) above
the workspace when Android WebView supports `MULTI_PROFILE` and Chromium
`>= 138`. Devices that do not meet both checks fall back directly to
[External links](#external-links) (Custom Tabs). Generated hosted sites and
presentations on `*.okou.app` are distinct origins and never open in
`AuthenticatedWebActivity`. The activity is transient: it does not restore
after process death (returning to the underlying screen instead).

- **Session & storage isolation:** Bind the WebView to a dedicated AndroidX
  WebKit profile (`okou-auth-web`) isolated from hosted presentation previews,
  clearing the profile's cookies and web storage before each fresh Clerk Native
  to Web SSO handoff (`Clerk.auth.loadInWebView`) and on sign-out or account
  reset.
- **Navigation safety:** Permit in-WebView top-level navigation only for
  `WEB_ORIGIN` (blocking `/sign-in*` and `/sign-up*` forms) and the configured
  Clerk Frontend API host during SSO handoff. Fail closed to the shared load-failure
  state with `Try again` on session-transfer failure, auth-form redirect,
  main-frame HTTP/network/TLS error, or renderer crash without ever exposing
  Web login forms or logging/persisting transfer URLs. Route external links and
  popups to Custom Tabs (and `mailto:` to email apps).
- **Chrome & Back:** Use the small Material 3 `TopAppBar` (`close` button,
  page title defaulting to `Okou` when no caller title is supplied, `⋮`
  (`ellipsis-vertical`) overflow menu with `Open in browser` using only an allowed destination URL),
  an overlay `LinearProgressIndicator` while loading with no layout shift, and
  a theme-matched WebView background to avoid white flashes. Honor
  `safeDrawing`/IME `adjustResize`, file chooser intents, render-process crash
  recovery, and Back precedence `IME → WebView history → close activity`.
  Sign-out, workspace switch, or required updates close the activity
  immediately.

## Back and restoration

Honor system Back and predictive Back everywhere. Dismissal precedence is:
IME → text selection → topmost menu, dialog, sheet, or system overlay →
in-app page navigation. Toolbar Back matches system Back's page target. Back
from workspace root leaves the app. Keep system edge gestures unobstructed.

| Origin                         | What Back restores                                                                                                                                                   |
| ------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat list                      | Workspace, filter, expanded Projects, scroll position, and originating row focus                                                                                     |
| Workspace search hub           | Query, category, secondary filter, scroll position, and row focus (following [workspace search return rules](../features/workspace-search.md#navigation-and-return)) |
| Find in conversation           | Query, match list position, and focus after visiting a hit; exiting Find restores conversation, draft, and reading anchor                                            |
| Tool details and editors       | Returns to the omnibox hub (preserving query, category, filter, and scroll) or to the contextual origin (chat, resources, or automation rule)                        |
| Settings                       | Child page returns to its parent Settings page; exiting Settings restores the prior chat, draft, or list                                                             |
| Preview or system confirmation | Restores the originating control or a surviving control in the same scope                                                                                            |

- **Reopening & deep entries:** Reopening the app restores the last open
  conversation, new-chat draft, or Settings destination; if a restored chat is
  no longer accessible, explain why and return to the list. Notification taps,
  chat links, and system shares dismiss transient panels and route to their
  target workspace/chat (or New Chat draft for system share). If a deep entry
  covers an in-progress authorization panel, keep verification attached to the
  original attempt and reachable from its source.
- **Nested adaptive panels:** In multi-level adaptive panels (such as Chat
  options and batch mail review), Back returns one level within the panel and
  restores originating focus (after dismissing IME and honoring any discard
  guard). At the panel root, Back dismisses the modal natively (including
  Android 14+ predictive sheet dismiss); active write locks hold the panel open.

### Back stack and live predictive previews

On phones, the chat list and search hub push to conversations, New Chat, For
You, or selected tool/artifact details; Settings and its child pages push in
both single- and two-pane layouts. Within the detail pane, a multi-entry back
stack supports returning from Conversation Resources, Full Code, inline
artifacts, Find results, opened Find matches, and cross-chat links back to their
origin—preserving repeated cyclic routes by stack position and failing closed if
a source thread becomes unavailable.

- During a physical edge-swipe predictive Back gesture, reveal the **live**
  underlying destination (keeping the revealed underlay non-interactive and
  hidden from input, keyboard traversal, and accessibility until Back commits).
- **Defer side effects until commit:** Show already available content and
  cached thumbnails/posters during the drag, but wait until Back commits before
  loading hosted presentations, preparing media, fetching another resource page,
  fetching a mail batch, or retrying missing images. Pause active video as the
  drag begins, keeping its surface clipped to the moving pane.
- **Guarded and non-previewed Back actions:** Dirty workflow editors, pending
  connector-permission edits, active write locks, share-selection mode,
  same-chat anchor jumps, and composer workflow pickers handle Back on release
  without a page-slide preview. IME insets pause page previews.
- **Workspace Search:** When Workspace Search owns Back (including wide layouts
  where Conversation Find is also open), dragging Back smoothly shrinks the
  search field back toward the Inbox header, fading in the workspace switcher
  and list menu over live Home, and cancels back to the intact query and
  selection if released early.

See [Motion](motion.md) for the exact page slide-over, parallax, and
reduced-motion rules.

## Stable layout and gestures

- **Anchor stability:** Keep the same scroll container and visible anchor on
  refreshes (using a stable message ID and viewport offset across history
  updates). Skeletons, empty/error states, and resolved content share the same
  content bounds; progress bars and Snackbars overlay without shifting scroll
  ranges.
- **Variable panels:** Measure panels like Queue and reference search from
  normal content at the current window and font scale, retaining their frame
  while open. Align short or empty results to body start, scroll overflow
  internally, and shrink decorative illustrations first when vertical space
  tightens.
- **Localized reflow:** Adding attachments, expanding Projects, changing
  filters, or resizing moves only the affected region while keeping controls
  reachable and preserving reading anchor and focus.
- **Gesture continuity:** Keep moving content continuous and clipped to its
  viewport during drags and predictive Back, keeping neighbors or equal-size
  placeholders present and reversing cleanly from the current offset.
