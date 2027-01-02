# Inbox

## Home toolbar

The list is workspace home. Follow [pane layout](../shared/layout-and-navigation.md#window-and-pane-rules)
and [app bars](../shared/layout-and-navigation.md#app-bars). Keep the two
header controls visible above the scrolling list.

- The [workspace switcher](workspace.md#workspace-identity-and-switching)
  pairs the logo with the one-line workspace name. Reserve the name’s place
  and disable switching until the workspace is known.
- The trailing `list-filter` capsule opens the [list menu](#filters-and-bulk-read).
  For any filter except `Chats`, include its name in `Callout` Medium (`16`,
  `500`) so the scope stays legible beside the workspace name.
  Announce the active filter.
- **Android** labels the menu `Filter`. In a single pane, add `arrow-right`
  (`Back to chat`) to the capsule. Return to the last
  conversation or New chat if that conversation is absent. Keep tool
  directories in [Workspace search](workspace-search.md).
- **iOS** labels the menu `Chat list`. Give the filter name priority over the
  workspace name in tight spaces. In two columns, include `panel-left-close`
  (`Hide sidebar`) unless a fold separates the panes. Keep the switcher clear
  of window controls. Follow [sidebar navigation](../shared/layout-and-navigation.md#back-and-restoration);
  with a hardware keyboard, `⌘1`–`⌘9` jump to the first nine chats outside
  Projects.

### Bottom bar

Place three [floating controls](../shared/components.md#floating-controls)
`12` units apart without a shelf. The account picture or initial opens
[Settings](settings.md). The middle `New Message` capsule (`square-pen`)
fills the available width and opens the workspace’s new-chat draft outside
Projects. The trailing `search` button opens [Workspace search](workspace-search.md).

- **Android** labels search `Search`. For a known [app update](../platform/android/app-updates.md#entry-and-presentation)
  badge the avatar and announce `New version`, except during the 24 hours
  after installing an update. Long-pressing `New Message`
  gives haptic feedback and opens [New project](projects.md#project-form).
  Expose that action to accessibility and leave the form open on release.
  A disabled capsule accepts neither gesture.
  Pin the bar `16dp` above the safe bottom with at least `16dp` side insets.
  The last row clears it by `8dp`. If the space below the header is less than
  the larger of `216dp` and `9em`, put the bar first in the scroll area with
  `8dp` vertical padding and show feedback above the safe bottom.
- **iOS** labels search `Search chats`. The capsule is tap-only. Align the
  icon and label to the leading edge with `16pt` insets when they fit. In
  narrow sidebars center them together with at least `8pt` on each side.
  Keep the transparent bar at the sidebar’s safe bottom even when the
  conversation keyboard appears.

## Filters and bulk read

The menu lists these filters in order, with a check on the current one.
Changing filters affects only this pane. Preserve each list’s scroll position.

| Filter | Icon | Include |
| --- | --- | --- |
| `Chats` (default) | `message-circle` | Active Projects and unarchived chats |
| `Unread` | `mail` | Unmuted unread chats, even individually archived ones, excluding running chats |
| `Archived` | `archive` | Archived chats and [archived groups](projects.md#organize-projects) |
| `Muted` | `bell-off` | Muted chats, including individually archived ones |

After the filters, separate `Mark all as read` (`check-check`) and
[New project](projects.md#project-form) (`folder-plus`) with dividers.
Enable bulk read for any eligible unread chat, including in collapsed Projects.
Disable it during submission and update indicators on completion. Muted chats
and [For you](for-you.md#inbox-entry) are exempt. Unmuting a chat acknowledges
its latest message. During Android startup the menu can offer project creation
before the list is ready to filter.

### Loading and empty states

Keep [For you](for-you.md#inbox-entry) first. Give the list no separate
heading. End every filtered view with a muted `Show all chats` row aligned
to the titles. It returns to `Chats`, restoring scroll and keyboard focus.

Show one quiet line below For you, without an illustration. Count every
visible Project as content, even when empty or collapsed. If there are only
Projects, end the default list at the last group.

| State | Presentation |
| --- | --- |
| First read | Inline spinner row beside `Loading chats…` below `For you` (not a full-page skeleton; delayed on Android, immediate on iOS) |
| First read failed | `Your chats could not be loaded. Try updating again.` with inline `Retry` |
| No chats | `Your chats will appear here.` |
| Only archived chats | `Your inbox is empty` followed by `Show archived chats` |
| Empty filter | `No unread chats`, `No archived chats` or `No muted chats` |

## Chat and Project rows

Show Projects first, then a hairline with `8` units above and below if
ungrouped chats follow. Within each group place pinned chats first, with no
divider. Status, unread and draft changes leave the order intact.

Use [standard list rows](../shared/components.md#list-rows-and-segmented-lists),
the [working spinner](../shared/motion.md#shared-rhythmic-timings-and-clocks),
and [live title transition](../shared/motion.md#in-place-transitions). Both
platforms share one row layout (`10`-unit horizontal gaps): a `22`-unit status
column (always present on Android; on iOS collapsing only when no chat in that
section carries a status emoji and no Projects appear beside it—holding the
chat's title status emoji, or a quiet `message-circle` glyph when none is set
so titles share one leading edge), one `Body` (`17`) title line (medium weight
when unread), and one trailing mark centered in a `20`-unit column showing the
highest-priority active state (`working` > `muted` > `unread` > `draft` >
`pinned`, using `20`-unit `QuietMark` icons and an `8`-unit `Running` unread
dot; screen readers announce all active states in that order even when only one
mark fits). Untitled and provisional rows read `New chat`. Split the
[status emoji](#chat-status) from the title, and use `bell-off`, `pencil`, and
`pin` for muted, draft, and pinned.

- Tap a Project to toggle it. Keep its title regular and show a muted
  `Archived` caption when applicable. Its `folder` opens to `folder-open` as
  the chevron turns from the reading direction to down. Indent children to
  the Project title’s edge, aligned at the trailing edge, without guides
  or placeholder rows.
- A collapsed folder shows one badge at its top end with a transparent
  `2`-unit cutout. An unread child takes priority (`6`-unit `Running` dot)
  over a working child (`10`-unit spinner). On expansion the badge disappears
  as individual indicators come into view.
- **Android** aligns row content to the header’s `24dp` edge without a gap
  after For you. Inset the focus outline `3dp`. Live marks scale and fade
  in place. Keep focus on the header during disclosure. Announce counts of
  unmuted unread and running children in the active filter when collapsed.
  Chat announcements list active states in trailing-mark order: `Active`,
  `Muted`, `Unread`, `Has draft`, and `Pinned` as applicable.
- **iOS** keeps an opaque sidebar ground under the rounded `14pt` selection
  so departing rows stay readable. VoiceOver announces `Expanded` or
  `Collapsed` for Projects and active chat states in trailing-mark order:
  `Working`, `Muted`, `Unread`, `Draft`, and `Pinned` as applicable.

### Row gestures and menu

Tap a chat to open it. Swipe to reveal named icon actions using
[swipe colors](../shared/foundations.md#theme-and-color), mirrored in RTL.
The leading side toggles read status for unmuted chats. The trailing side
offers Archive or Restore (`Unarchive` on iOS) on the outside and
`Delete chat` inside. A full swipe invokes the outer action. Deletion always
requires confirmation.

- **Android** lets one row stay open. Tap the row, scroll or swipe another
  row to close it. A full swipe gives haptic feedback before committing on
  release. Rows leaving the filter slide out and close the gap, including
  an empty filtered group. Other rows settle back into place. On an active
  Project only the header slides to reveal leading `New chat` (`square-pen`).
  It opens the workspace draft targeting that Project.
- **Android menus** open on long press, right-click or the context key.
  Head the menu with the row name and focus the first action. Offer pin,
  pin order, mute, eligible read actions and [Manage chat](#manage-chat),
  then archive or restore after a divider. A Project offers `New chat` when
  active, [ordering](projects.md#organize-projects), archive or restore,
  `Rename` and a separate `Delete project`.
- **iOS** uses native swipes for chats. A Project has a context menu with
  `New chat`, `Archive project` or `Restore project`, `Rename` and
  `Delete project`. Long-pressing a chat
  opens a read-only `320 × 300pt` preview above its menu. Show `Loading chat`,
  recent turns with timestamps and working status, `No messages yet` or
  `Preview unavailable` with `Open the chat to try again.`

### Manage chat

On iOS, use the native chat menu directly. In the list, order actions as
`Pin chat` or `Unpin chat`, `Share chat` for the open chat, `Move up` and
`Move down` for pinned chats in `Chats` (disable unavailable directions),
`Rename`, [Move to project](projects.md#move-to-project), `Status`,
`Mute chat` or `Unmute chat`, then `Mark as unread` when unmuted.
Separate `Archive chat` or `Unarchive chat` with a divider. Keep
`Delete chat` and `Mark as read` on swipes.

On Android, the row menu and [conversation menu](conversation.md#transcript-and-app-bar)
offer `Manage chat` (`sliders-horizontal`) when actions are available. Open an
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
at the top with the current chat title below `Manage chat`.

- From the conversation, lead with eligible pin, read, mute and archive
  actions. Use equal-width tiles (`OnSurface` icons on `SurfaceContainerHigh`,
  `Error` for enabled Delete) with labels below icons, switching to rows if any
  label would wrap. The list menu already has these actions.
- Show eligible `Rename chat`, [Status](#chat-status) and
  [Move to project](projects.md#move-to-project) in order. Separate
  `Delete chat` with a divider. Preserve focus on the action when its label
  or layout changes.
- Editing opens a [nested page](../shared/motion.md#adaptive-panel-transitions).
  Back steps out to management. Dismissing the root returns focus to the
  origin without reopening the menu. Close on completion or loss of the target.

Trim chat names and require a nonblank title. On Android, Done submits and
shows `Saving…`. Preserve edits on failure. On iOS, reopen the rename alert
with the entered name and error.

### Chat status

Offer ✅ `Done`, 🔥 `Urgent`, ❌ `No`, ⚠️ `Risk`, 💡 `Idea`, ❓ `Question`,
⏳ `Waiting`, 👀 `Watching` and 🚀 `Shipped` in order. Separate `Clear status`
(`x`) from presets. Status is independent of run, mute and read state.

- **Android** offers `Status` (`circle-check`) for a renameable, nonblank
  title. A status is a leading emoji on its own or followed by a space.
  Keep all other text and spacing intact. For example, setting 🔥 on
  `🚀Launch 🇯🇵` produces `🔥 🚀Launch 🇯🇵`. Show a non-preset emoji first as
  `Current status`. Selecting the current choice closes without a change.
  Offer removal only if text remains, using `Remove first emoji` if the
  next emoji would become the status. An emoji-only title can be replaced
  or renamed. Keep choices stable and block dismissal while saving. On
  failure keep the panel open for retry with `Couldn’t confirm the change to
  chat status.`
- **iOS** uses a checked `Status` submenu in the row and open-chat menus.
  Recognize the first emoji in the title and allow clearing an emoji-only title.

## Reads and local state

Show available chats, Projects and unread status for the current account and
workspace on entry. Remember disclosure and per-filter positions for that
workspace. Start in `Chats` with Projects collapsed by default. Refresh the chat
list silently however old its rows are, without a top progress bar. Apply the
[content read rules](../shared/state-and-feedback.md#content-reads) separately
to chats, Projects and unread status. Keep each confirmed result, even an empty
one, visible without a notice when background refreshes fail together.

- **Android** continues automatic retries for recoverable failures. Keep the
  first-load error when the active filter lacks required data. Inline
  `Retry` reloads only the missing resource. Load chats first when missing,
  then check whether an empty Inbox needs Projects or the Unread filter
  needs unread status. Keep other requests and server waits intact.
  If personal chats are visible but project information is unavailable,
  offer `Retry` to reload only Projects. If another filter needs its own
  first-load error, show the pending Projects action again when returning
  to Chats. In any filter, offer `Retry` if the app
  cannot refresh unread status after a successful `Mark all as read`.
  Keep that offer across filter changes until dismissal, recovery or leaving
  the list. This `Retry` checks only unread status. If the check fails again,
  offer `Retry` immediately. If the action itself fails, show only its error.
- **iOS** also recovers automatic read receipts silently. If Projects fail to
  load and no snapshot is available, show `Couldn’t load projects` and `Retry`
  below For you or in the picker.
  Start reads on demand without waiting on a timer. Let Ably maintain the
  connection. Once both subscriptions are ready, catch up the workspace once
  per recovery. Resume interrupted reads and queued changes on foregrounding.
  A failed read waits for another invalidation, recovery or explicit retry.

## List writes and Undo

Reflect chat archive, pin, reorder, mute, read and move actions immediately.
Prevent duplicate actions and restore unconfirmed changes on failure.
For group actions, follow [Organize Projects](projects.md#organize-projects).

`Delete chat?` requires destructive `Delete`. Explain that running tasks stop
immediately, linked automations pause and deletion cannot be undone. Return
to the list if the deleted chat was open.

Use [floating feedback and Undo](../shared/state-and-feedback.md#floating-feedback-and-undo)
for confirmed changes.

- **Android** offers `Undo` for `Chat archived`, `Chat unarchived` and manual
  `Chat marked as read` in `Unread`. Disable the offer while another action
  on that chat is pending. Keep it only while the original change applies.
  Report `Couldn’t mark chats as read.` and `Couldn’t delete the chat.` on
  failure.
- **iOS** offers archive, unarchive, `Chat muted` and `Chat unmuted` Undo.
  Archiving an open chat returns automatically to the list (with immediate Undo
  reopening the chat and its draft), and both Archive and Unarchive Undo
  announce reversal with one plain `"Undone"` confirmation. Reversing mute shows
  the opposite action with a new offer. Archive, delete, mute and move failures
  keep a floating `Retry`. Pin, order, read and status failures show the
  `Unable to update chats` alert.

## Verification

- Check header and bottom actions in a narrow sidebar, short window and
  large text. Resizing preserves the active chat, draft and filter.
- Check loading, first failure, empty filters and the return to all chats.
  Bulk read respects collapsed Projects, muted chats and For you.
- Compare working, muted, unread, draft and pinned rows with their screen
  reader announcements. Expand a badged folder with reduced motion.
- Swipe in both reading directions. Confirm that only the outer action can
  run on a full swipe and deletion always asks first.
- Rename, change status and move from both menus. Check keyboard return
  and failed edits.
- Fail chat, Project and unread refreshes together with populated and empty
  results. Verify quiet recovery and that a failed action still gets feedback.
  Undo disappears when the corresponding change no longer applies.
- On Android, retry missing Projects and unread confirmation while the chat
  list is rate limited. Switch filters and verify each retry updates only its
  own data, the list keeps its place and the write runs once.
