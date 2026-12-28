# Projects

A Project groups chats within a workspace. [Inbox](inbox.md#chat-and-project-rows)
owns the rows, disclosure and filters. A chat keeps its messages, drafts,
running tasks and global pin order when it moves.

## Project form

`New project` in the [list menu](inbox.md#filters-and-bulk-read) and
`Create and move` use one [mixed form](../shared/components.md#mixed-form-sheets).
Show `Project name` and an optional `Computer folder` row in an adaptive panel
on Android or an inset grouped sheet on iOS. Anyone who can create a Project
can open the form without computer access. The Android [composer](composer.md#project-target)
also uses this form to defer creation until the first message.

Require a name of 1–120 characters after trimming surrounding whitespace.
Keep the entered name when changing or clearing a folder. If the name is blank,
suggest the folder name, limited to the allowed length. Ask before discarding
unsaved edits.

- Show the chosen computer and path with a clear action. Warn that the folder
  cannot change after creation. A Project can also be created without a folder.
- If access is lost, hide the path and keep the name. Require a new accessible
  selection or an explicit clear before creation.
- Preserve the editable form on failure. Retrying the same request after an
  uncertain result must not create a duplicate. On Android, reserve space above
  the actions for `Creating…` or `Checking…`, a muted unconfirmed result or a
  rejection in `Error`.
- A new Project appears expanded. After standalone creation on Android, switch
  to `Chats`, scroll to the Project and return keyboard focus to its header.

### Choose a computer folder

Search personal and shared [Computers](computers.md#catalog) the user can
access. Disable offline computers. Browsing leaves
[Agent access](computers.md#agent-access-policy) unchanged.

1. Start at the computer’s home folder (`~`) or the selected folder. Show
   tappable ancestors, a parent row and subfolders. Mark an incomplete list
   even when it has no results. Show an empty state only for a complete list.
2. Allow a typed path. Preserve spaces and exact folder names. Abbreviate
   only the home folder and its descendants with `~`. A home abbreviation or
   trailing slash can resolve to the same folder. Treat a different folder as
   a failed read.
3. While opening a folder or after failure, keep the last listing visible but
   unselectable. Bring the error and retry action into view. Let the user
   retry or browse elsewhere. A typed path’s error applies only to that entry.
   Cancelling the edit restores the previous directory and any retry action.
   Loss of access clears both the listing and path entry.
4. Opening a folder only browses it. Enable selection after a successful read
   when the full path is at most 1,024 characters and has no surrounding
   whitespace. Explicit selection returns to the form with the keyboard closed.
   Back preserves the previous choice.

## Move to project

Choose `Move to project` from [chat management](inbox.md#manage-chat).
Mark the current Project with a check when listed. Include `New project` and,
for a chat already in a Project, `Remove from project`. Creating and moving
succeed together. Offer the same safe retry as the [Project form](#project-form).

- **Android** uses a nested picker listing active Projects in order.
  Show `Search projects` above the list for more than eight active Projects.
  Group creation and removal separately. Moving into a collapsed Project
  brings its header into view and restores keyboard focus there.
- **iOS** lists workspace Projects, including archived ones, in a modal picker.
  Use `Search projects` to filter by name. Disable the current Project.
  Use `folder-plus` for creation and `folder-minus` for removal.

## Organize Projects

Keep a group and its children together when its position changes. For archive,
restore and deletion, Android updates the list immediately and reverses the
list change on failure. On iOS, disable the Project header while saving and
update the list on success.

- **Rename** uses the same name rules as creation. On Android, `Rename project`
  opens a single-field dialog. Done submits and shows `Saving…`. Keep edits
  on failure. On iOS, reopen the native alert with the name and error.
- **Order** on Android uses `Move up` and `Move down` to swap with the adjacent
  visible Project. Disable unavailable directions and preserve hidden groups’
  relative order and keyboard focus.
- **Archive** hides a Project from `Chats` and `Unread`. In `Archived`, show
  archived Projects even if empty, along with all their chats. For an active
  Project show only its independently archived chats. Archive and restore keep
  membership, individual archive and pin states, drafts, runs, order and
  expansion. A new unread reply in an unmuted chat restores the Project.
  After restoration, only unread activity since the last archive counts
  toward `Unread`.
- **Delete** asks `Delete project?` and explains `Your chats will be kept and
  moved out of this project.` Keep the chats and any unsent new-chat draft.
  Other Projects remain editable.
  - **Android** hides `Move to project` for affected chats during deletion.
    If the open draft targets this Project, switch it to `Outside projects`
    immediately, keeping its text and selection. If deletion fails, show
    `Couldn’t delete the project.` and leave the draft outside the restored
    Project.
  - **iOS** clears the matching draft’s Project only after deletion succeeds.

## Verification

- Create and rename at the name limit. A failed save keeps the entered name.
- Browse a long or incomplete folder list. Failed navigation leaves a visible
  retry and no selectable stale folder.
- Choose, change and clear a folder. Check the binding warning, Back, access
  loss and keyboard reachability in a short window with large text.
- Check active and archived destinations. Create and move once, then move to
  a collapsed Project and back out. Check focus, drafts and pin order.
- Reorder, archive and restore a group with independently archived children.
  Check each filter and the empty group.
- Delete a Project with a chat and an unsent draft. Check that both survive
  and verify the draft’s destination after success and failure.
