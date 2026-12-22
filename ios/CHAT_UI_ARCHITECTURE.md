# Chat UI architecture

Use [iOS development](../docs/ios/ios-development.md) and
[iOS ccstate](../docs/ios/ios-ccstate.md) for reusable package, state, and task
ownership rules. This component guide describes the chat implementation.

## Reference

The primary reference is the [official Telegram iOS client](https://github.com/TelegramMessenger/Telegram-iOS).
The following source was inspected at commit
`6ad963e5b62d354da79040f388ae2b9132fb17b8` on October 7, 2026.
Telegram uses UIKit and its own display nodes, list transactions, and reactive
data layer. The useful reference is how it separates work and preserves state.
The Okou implementation described here is independently written.

| Responsibility                            | Telegram reference                                                                                                                                                                                                                                        | Okou ownership                                                                        |
| ----------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| Account and feature services              | [TelegramEngine](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/TelegramCore/Sources/TelegramEngine/TelegramEngine.swift)                                                                     | AuthenticationService; workspace-scoped ChatSync, ChatCommands, and feature stores    |
| Serialized durable data                   | [Postbox](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/Postbox/Sources/Postbox.swift)                                                                                                       | ChatCache actor; raw snapshots and ordered events                                     |
| Stable history updates                    | [PreparedChatHistoryViewTransition](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/TelegramUI/Sources/PreparedChatHistoryViewTransition.swift)                                                | ChatEventProjection; stable message IDs in the collection snapshot                    |
| Visible rows and asynchronous preparation | [ListView](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/Display/Source/ListView.swift)                                                                                                      | UICollectionView reuse and measured row sizes; MarkdownWorker actor                   |
| Reusable text preparation                 | [ChatMessageTextBubbleContentNode](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/TelegramUI/Components/Chat/ChatMessageTextBubbleContentNode/Sources/ChatMessageTextBubbleContentNode.swift) | MessageMarkdownCache; value-based MessageBodyView equality                            |
| Directional gesture recognition           | [InteractiveTransitionGestureRecognizer](https://github.com/TelegramMessenger/Telegram-iOS/blob/6ad963e5b62d354da79040f388ae2b9132fb17b8/submodules/Display/Source/InteractiveTransitionGestureRecognizer.swift)                                          | SidebarPanGesture rejects vertical movement and restricts opening to the leading edge |

## Data and presentation flow

```mermaid
flowchart TD
  Realtime[Typed realtime invalidation] --> Workspace[WorkspaceStore and scope lifecycle]
  Workspace --> Navigation[ThreadListStore]
  Workspace --> Conversation[ConversationStore per thread]
  Navigation --> Sync[ChatSync actor]
  Conversation --> Sync
  Navigation --> Commands[ChatCommands actor]
  Conversation --> Commands
  Commands --> API[Canonical API]
  Sync --> API
  Sync <--> Cache[ChatCache actor and SQLite]
  Sync --> Projection[Domain events and pure projections]
  Projection --> Conversation
  Conversation --> Window[ConversationRenderWindow]
  Window --> Prepare[MarkdownWorker actor]
  Prepare --> Presentation[Bounded workspace Markdown cache]
  Presentation --> Measure[Bounded row measurement hosts]
  Measure --> List[UICollectionView with stable IDs and measured sizes]
  List --> Body[Textual renders prepared attributed content]
```

The server event protocol remains the authority. Presentation caches contain
derived content, have no synchronization cursors, and are disposable. Each
WorkspaceStore owns its Markdown cache, so account/workspace replacement also
replaces that cache. Closing the store or receiving a memory warning clears it.

## Feature and task ownership

WorkspaceStore owns selection, new-chat creation, realtime invalidation batching,
and the lifetime of its feature stores. The cache scope is supplied when the
store is created and cannot be rebound while requests are in flight. Session
identity still fences network tokens; durable cache identity remains API origin,
user, and workspace so a renewed session can reuse confirmed data.

ThreadListStore owns the thread list, navigation data, and list action state.
ConversationStore owns one thread's projected history, draft, optimistic inputs,
loading/send/stop state, and a bounded disposable row-measurement cache. Rebuilding
the detail view reuses sizes only for an equal row revision, width, and Dynamic
Type category. Memory pressure and conversation closure clear these sizes.
Detail views consume the conversation directly;
the composer accepts a draft binding and explicit action inputs. They do not
index workspace-wide message or operation dictionaries.

Each feature store owns its refresh task and coalesces invalidations received
while it is running into a subsequent read. Closing a workspace cancels its
creation, refresh, pruning, navigation, list-action, and conversation tasks.
ChatSync additionally serializes per-thread catch-up across actor suspension
points, including reads performed by Stop. ChatCommands owns mutations and
retains the existing shared-setting preparation and verification before Send.
A persistent event with the original client event ID remains the only successful
reconciliation of a pending input, including a revoked input.

Thread-list notifications refresh the list. Message notifications refresh their
resident conversation and the indicator snapshot; detail notifications refresh
their resident conversation. Read-cursor notifications refresh indicators.
Reconnect and foreground activation catch up the list and selected conversation.
Unopened conversations catch up when opened. Notifications carry invalidation
identities only, never authoritative message content. HTTP 426 from navigation,
indicators, or conversation operations blocks the workspace and closes its work.

The local [ChatData package](Packages/ChatData/Package.swift) owns APIClient and
wire DTOs, ChatSync, ChatCommands, model selection, and ChatCache. It declares
ChatDomain as its only package dependency and uses Apple system frameworks for
HTTP, logging, synchronization, hashing, and SQLite. App code imports ChatData
through public client/service/cache APIs and the navigation DTOs it consumes;
other wire types and preparation helpers remain internal. Token provision stays
an injected closure, so authentication and realtime SDKs remain App adapters.

The local [ChatDomain package](Packages/ChatDomain/Package.swift) owns message
and thread models, domain event inputs, ChatEventProjection, and ChatThreadReplay.
Its target has no package dependencies and imports only Foundation. ChatData,
feature stores, and views explicitly import ChatDomain; the package cannot
reference App types such as WorkspaceStore or networking/cache implementations.
The compile-time direction is App/feature stores to ChatData to ChatDomain.
Public value initializers and replay entry points define this dependency boundary.
Realtime notification parsing and presentation-window state remain in the App.

Wire rows, snapshot DTOs, raw JSON, and synchronization cursors remain in the
network/data layer. They convert to ChatEvent, ChatThreadChange, and ChatThread
before pure domain replay. The raw bytes and existing SQLite schema remain
unchanged, so installed-client caches and API payloads need no migration.

The workspace normally retains up to eight conversation stores in least-recently
used order. This is a soft count bound: selection, drafts, pending delivery,
active work, and ongoing operations protect a conversation. Dirty raw rows from
a failed SQLite write also prevent eviction until persistence succeeds. A memory
warning clears Markdown preparation and releases eligible dormant conversations,
including their clean raw history cache. Reopening hydrates SQLite and catches up
from its cursor; event replay is never truncated to achieve a memory bound.

WorkspaceStore also owns one coalesced background history-warming task. It warms
the latest 100 threads by activity time and threads with active/unread indicators,
excluding resident conversations that already own foreground synchronization.
The existing batch event endpoint advances SQLite cursors without constructing
conversation stores or retaining unopened histories in memory. Snapshot recovery
stays outside the per-thread foreground lock, and publication skips a batch whose
starting cursor has been overtaken by a foreground read. Closing the workspace or
receiving memory pressure cancels warming. Ordinary warming failures leave the
normal cache-first open path available; a force-upgrade response blocks the scope.
One native loading indicator covers initial history loading and layout preparation
while no message content is displayed. It reveals only after 100 ms and disappears
as soon as message content, including a local pending message, is displayed.
Cache-ready rows commit without another asynchronous measurement pass.

Network decoding, event replay, and SQLite access belong to their existing
service/storage actors. Markdown parsing now runs serially on a separate actor.
The last four messages are prepared before publishing history, because that is
the initial landing viewport. Older messages prepare on demand. Concurrent
requests for the same source share work. The cache retains at most 256 entries
and an estimated 8 MiB of source/attributed-run cost; this is not a process RSS
limit. A single oversized message can still render without being cached.

The prepared parser matches Textual 0.5.0's Foundation parser with no optional
syntax extensions. Changes to that dependency or enabling extensions require
checking this contract. Textual still performs SwiftUI layout, attachment
loading, selection, and syntax highlighting on its own execution paths;
background Markdown parsing does not make all rendering asynchronous.

## Progressive history presentation

The PWA transcript in `create-chat-thread.ts` starts with ten render groups and
expands its suffix ten groups at a time. It does not maintain a constant-size
viewport window. The iOS transcript follows the same progressive policy with
four groups, both when it opens and for each earlier page: a phone screen rarely
shows more, and every row is measured before it appears, so fewer groups open
the conversation sooner. It retains native UICollectionView cell reuse. Its
presentation groups follow role changes and work-section boundaries. Work controls and individual messages have
separate stable row identities, so expanding a section preserves native cell
reuse and does not combine its messages into one large hosting view.

ConversationRenderWindow is a pure presentation helper. ConversationStore keeps
the complete projected history and pending inputs, owns local work-section
expansion state, derives visibleItems when the projection or window changes,
and owns one history-expansion task. Section expansion changes only disposable
presentation rows; cached events and synchronization cursors remain unchanged.
The scroll coordinator anchors an explicit section toggle to its stable control
row before the collection inserts or removes the individual message rows. Expansion
prepares only the four rows immediately preceding the current boundary through
the existing bounded Markdown cache. After preparation it expands the current
projection, so concurrent refreshes and sends cannot be overwritten by a stale
prepared array. Closing a conversation cancels the task.

ChatDetailView renders the visible suffix and forwards lifecycle, message changes,
and user actions to its ConversationScrollCoordinator. Each detail-view identity
owns one coordinator. An explicit latest/history intent owns bottom following and
whether reaching the bottom resets the window. Initial positioning and native
motion remain separate state: a history intent may coexist with a user drag or an
ongoing native animation. Native user interaction establishes the viewport when
initial positioning has not completed; a delayed initial request then yields to
that interaction. Raw metrics and phases are not observed by the view;
only intent and bottom-button visibility affect its rendering.

The coordinator binds weak anchor callbacks while mounted and clears them on
exit. It owns its history-expansion request task; newer user scrolling, a bottom
request, or disappearance invalidate post-await corrections. ConversationStore
still owns the expansion operation and its prepared render window, while the
view's latest-message task retains SwiftUI cancellation ownership. Native sizing,
reuse, motion completion, and actual offset correction remain with the existing
collection and anchor.

Scrolling near the top loads one earlier page after each user scroll settles;
layout and restoration callbacks cannot request another page without a new gesture.
The fixed-height loading row shows only a spinner while preparing and presenting
the page, and retains its accessible Load earlier messages action for short windows.
Initial positioning follows the latest message. Reading history pins the window boundary, and
incoming messages preserve the reading position. A local send follows its new
row. The explicit bottom button shrinks the window after reaching the bottom.
Resident stores retain their expanded window and reading position; an evicted
and recreated store starts with the latest four groups after hydrating full
durable history.

ConversationCollectionView owns native cell reuse, sizing, refresh, and scroll
callbacks. SwiftUI still renders each message. Before applying a snapshot, it
prepares Markdown and measures rows in temporary hosts, mounting at most four
per pass and keeping at most twelve alive. A row change during preparation keeps
running measurements that still cover most of their rows and measures only the
rows they do not, then publishes the latest rows once all of them are measured.
It samples settled layout and caches pixel-rounded heights by presentation
revision, container width, and content-size category. The collection uses those
sizes with automatic self-sizing disabled. Reused cells keep their settled
heights when they reenter the viewport.
Pending snapshots and asynchronous attachment height changes wait until scrolling
ends. Attachment observations are checked against their row revision, width, and current native cell identity;
the resulting resize preserves the visible row or follows the bottom. Closing
the controller cancels preparation, resize, and refresh tasks. This bounds live
measurement views without eagerly retaining the whole expanded history.

The collection captures a message ID and its content offset from native row
geometry, including row spacing, without waiting for SwiftUI markers to mount.
It freezes the reading anchor before applying a snapshot and restores the native
offset immediately after layout. ConversationScrollAnchor registers weak markers
for mounted message rows and verifies the position on subsequent display frames.
The collection accepts only markers inside the current native cell for that message. Marker
readiness and geometry publish reading-position changes on a display frame even
when the scroll metrics have not changed. Capture waits until the measured
snapshot matches the native viewport width and content-size category, so a
transition's intermediate geometry cannot overwrite the saved position. It restores
that offset after a snapshot or attachment resize. The collection first
materializes the identified row and the anchor corrects its offset on the next
display frame, then verifies two settling frames without polling while idle.
Ordinary user scrolling only records a position; it does not schedule offset
corrections. If replay revokes a row before the collection reports its new
geometry, the bridge uses the reading
position accepted by the store rather than restoring the removed identity.
The bridge uses the public UIScrollView ancestor and contentOffset APIs;
it does not replace the delegate or depend on private implementation classes. User
tracking cancels restoration, including already scheduled layout corrections.
Bottom requests also correct the native offset after viewport insets change,
including when a send error increases the composer's height. Animated scrolling
pauses these corrections until scrolling settles.

Revocation can remove a valid presentation identity. The window advances a
removed boundary to the next surviving row, and a removed reading anchor moves
to the next surviving message, or the preceding survivor when there is no next
message. If no previous message survives, initial/latest positioning applies.
This is presentation recovery for a normal event operation, not protocol or
cache compatibility. Full replay, API contracts, and SQLite storage are
unchanged. Ten groups are not a message-count or process-memory limit: a single
role group may contain many messages, and backward expansion grows the suffix.

## Interaction and update rules

- Opening the sidebar starts at the leading 28 points and requires predominantly
  horizontal movement. Position tracks the finger and settles using distance or
  velocity. A cancelled gesture returns to its starting state.
- Swiping left on the exposed main panel closes the sidebar. The sidebar list
  retains its own archive swipe actions. Code and tables retain horizontal
  scrolling outside the opening edge.
- Capture the original touch position before recognition. Allow simultaneous
  recognition with SwiftUI/UIKit recognizers while rejecting unrelated drags
  through the direction/edge gate;
  these include relationship and responder recognizers, not only pan subclasses.
- Initial history positioning happens without an insertion animation. A new
  incoming message follows only while the user is following the bottom. A local
  send requests bottom positioning. The explicit bottom button resumes following.
- User scrolling stops automatic following. Content growth corrects an existing
  bottom request only when the viewport is actually away from the bottom.
  Measurements at the bottom do not issue another scroll command. Refreshing
  equal history does not publish another history value, and equal message bodies
  skip rebuilding their renderer.
- Prepared content is tied to its source. Cancelled/recycled row tasks cannot
  install an old result into a newer message.
- A finished assistant message can present a trusted, current-thread MCP form.
  Confirmations and one required choice of up to four options stay inline.
  Other fields open the native approval sheet.
  Edits, defaults and sheet dismissal never send. Submit includes validated values,
  while Decline to answer and Cancel request send distinct actions without values.
- Member links identify a request and, for tool grants, its target. Load the
  authenticated form inside the card. Only matching grants allow a duration
  selection and native reverification on approval. Verified Google choices
  submit the selected value directly, including denial. Localize standard
  choices only when the action, value and label match. Distinguish reading
  a draft from sending it and preserve custom policy text. Use `Always allow`
  when the Gmail heading names the operation and the only persistent choice
  covers that operation. Spell out distinct scopes and recipient limits.
  Persist the member decision before delivering the returned callback with
  the request ID. Put the callback in the assistant context and display the
  saved decision in the chat bubble. A recovered decision can resume Chat
  without repeating the answer.
- The approval registry shares one form draft and operation per request ID.
  Edited drafts and unconfirmed responses protect the card and conversation
  from cache eviction. They remain in memory only for the workspace session.
  Persisted conversation events and the input status endpoint confirm answers.
  Both event IDs use that request ID. If a send has an uncertain outcome, the
  card can check the receipt again without repeating the write.

## Further evolution

Keep the durable protocol and presentation pipeline separate. If profiling shows
that long individual Markdown messages still spend too much time in SwiftUI
layout, the next renderer experiment should use a native collection view and
measured text/block layout, behind the same ChatMessage input. Telegram's
asynchronous node layout is a useful design reference for that experiment.
Migrating the whole application to a new UI framework is not needed to try it.

Keep feature state isolated as capabilities grow. ChatDomain establishes the
first compile-time boundary; additional modules should follow actual ownership
needs. API contract generation and cross-language CI consumer selection remain
separate work.

## Verification

Follow the [iOS testing standard](../docs/ios/ios-testing.md) for test boundaries,
external fixtures, observable assertions, layout readiness, resource ownership,
and runtime/device acceptance. Package suites protect ChatDomain's public value
and replay contracts and ChatData's real HTTP, synchronization, and SQLite
boundaries. App admission tests prioritize in-process feature commands and
observable protocol, persistence, recovery, and ownership outcomes. Keep only
necessary product-specific native input bridges; ordinary rendering, geometry,
and appearance are on-demand acceptance. Do not substitute private cache,
pending flags, object identity, or renderer snapshots for those outcomes.
See the [README](README.md#ci) for executable commands and current CI ownership.

Changes to the history container require native verification of sidebar
opening/closing and cancellation, vertical history and horizontal code/table
scrolling, bottom positioning, refresh while reading, copying, text selection,
and keyboard/composer behavior. Observe the visible row position across
prepends, height changes, refreshed content, resident-detail reopening, and
local sends. Width and Dynamic Type changes require actual native layout
verification; reuse and viewport changes must preserve the reading/following
contract.

Use on-demand native acceptance for position, layout, scrolling and animation
changes instead of adding admission UI matrices. Real touch arbitration, VoiceOver,
menus, and keyboard transitions require explicit native acceptance as described
in the testing guide. Use a physical-device Release build and Animation Hitches
for frame-pacing claims. Simulator responsiveness, CPU samples, and historical
checkpoints do not establish current device performance. Record task-specific
measurements and acceptance evidence in the owning PR or issue.
