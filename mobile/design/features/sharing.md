# Sharing and access

Show exactly what will be shared, with whom and at which address. Use the
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
on Android and grouped modal sheets and system sharing on iOS.

## Confirmed links

Keep the confirmed address and effective audience separate from draft
edits. Apply [write recovery](../shared/state-and-feedback.md#write-results-and-reconciliation)
to creation and access changes. Retrying an unconfirmed creation must
resolve the same snapshot and audience without creating a duplicate.

- Confirm access before handing off a link. Copy a newly created conversation
  link once with [clipboard feedback](../shared/state-and-feedback.md#platform-differences-floating-feedback-and-undo)
  (`Link copied` when the system gives no confirmation). If copying fails,
  show `Couldn’t copy link.` and keep the address available to retry.
- On Android show audience choices as whole-row radio buttons with wrapping
  explanations naming the workspace. Reveal and keyboard-focus the selected
  option. Keep choices readable during submission. Wrap the confirmed address
  in a separate grouped row. Reserve at least `88dp` for the primary action
  and keep its width stable through
  `Creating link…`, `Saving…` and `Checking…`. Announce status above the
  action, reserving up to two lines and letting longer messages scroll.
- After an uncertain access save on Android, show `Couldn’t confirm access.`
  and `Last confirmed access`. Keep `Manage access` or `Save` available to
  check again. Withhold copy and share until access is confirmed. A failed
  check alone cannot change link availability. If a check confirms the old
  audience but the edit is rejected, retain the edit and offer link actions
  for the confirmed audience on return.

### Sharing edits

If the user loses permission to manage sharing, prevent further edits and saves.
While the current role or audience is unknown, disable `Save` unless it
[rechecks link access](#confirmed-links) after an uncertain save on Android.

When access changes before submission, compare the selection with the latest
confirmed access and update any warning about who will lose access. A
confirmation is valid only for the role, audience, and selection the user
reviewed.

- If the selection is still valid and differs from confirmed access, keep it and
  leave `Save` enabled. Require a new tap on `Save` without asking the user to
  choose again.
- If the selection now matches, clear the warning and disable `Save`. Follow
  later access changes until the user edits again.
- If the selection is no longer available, disable `Save` until the user makes a
  valid choice.

## Conversation sharing

Open `Share chat` (`share-2`) from a confirmed conversation’s menu or share
a [single reply](#single-reply) from its action bar. A snapshot includes
whole selected messages and excludes future messages.

New conversation snapshots default to `Anyone with the link` wherever an
audience selector is shown. Put it first so its description is visible on
small screens, followed by `People in this workspace` and `Only me`. Use
the same labels in menus, selected values and link management. Show the
confirmed audience when managing an existing link.

### Selection

Stay at the reading position. Show `N selected` and a close action in the
top bar. Replace the composer with `Only selected messages are included`,
the audience and `Share`. Restore the draft and reading position on exit.

- Make each eligible message a toggle named by speaker and text. Disable
  links and reply actions inside it. Highlight selected rows with
  `state-selected` and ordinary foregrounds (`16` corners extending `8` beyond
  the text) plus a `PrimaryAction` circular mark with an `OnPrimaryAction`
  check. Keep `Share` disabled with no selection.
- Include delivered prompts, automation inputs and saved visible replies.
  Omit drafts, pending or rejected messages, revoked content, intermediate
  work and completion-only entries. Skip messages containing
  [one-run attachments](conversation-content.md#sent-attachments) or files without
  a safe display target, including any preceding prompt in a reply share.
- **Android** starts with no messages selected. Use
  [in-place transitions](../shared/motion.md#in-place-transitions) and a
  `22dp` round mark in the avatar slot. `Select all` covers eligible history
  present on entry. `Deselect all` clears it.
- **iOS** offers `Clear` beside the footer note.
  Check [AI data sharing consent](../shared/state-and-feedback.md#platform-compliance-and-consent-gates)
  before creating a conversation link.

### Single reply

On Android open `Preview` with `Who can view` first, followed by the scope
and selected messages in conversation order. Explain that
the snapshot includes all choices, attachments and linked artifacts in the
selection. Finish with `Create link`.

On iOS offer `Copy link for the workspace`, `Copy public link` and
`Share text…` directly. The link actions create and copy the snapshot after
consent. Confirm with a check and haptic feedback or show the
`Couldn't create a link` alert.

### Snapshot content

In both Android selection and reply preview, keep shared content read-only.

- Keep workspace paths and skill names literal. Do not upload workspace
  files or expose private context, run details or source identifiers.
  Wrap trigger subjects fully. Show the workflow brief or name above
  attachment-only triggers. Use the same image filenames as the chat.
- In local read-only share selection and preview, render the active visible
  Options choice text (preserving link labels and image descriptions without
  revealing hidden destinations); the published conversation snapshot still
  includes the whole message with all original choices rather than narrowing it
  to the local preview selection.
- Show completed assistant [HTML previews](conversation-content.md#code-and-diagrams)
  in place. Use source for examples, ordinary code or unavailable previews.
  Each reader’s own preview setting applies to the original content.

### Create and manage a link

`Share` creates the selected snapshot. Show `Creating link…` and hold the
submitted selection and audience while unresolved.

- **Android** offers `Create link` to resolve an unconfirmed attempt.
  On success open `Link created` with the address, `Who can view`,
  `Copy link` and, when others can view, `Share link`. Open `Manage access`
  from the audience row. Back returns to the confirmed link. Closing returns
  to the chat. Completed links also appear in `Chat resources`.
- **iOS** locks selection and replaces the footer actions with `Manage link`,
  `Copy link` and `Share…`. `Manage link` opens the `Share chat` sheet with
  `Link ready`, `N selected`, a selectable address, `Who can view`, copy
  (`Copied`) and system sharing. End with `Only the selected content is
  shared. New messages won’t be added.`

## Artifact sharing, export, and access

Use the [artifact preview](artifacts.md#preview-framing-and-containers)
for toolbar placement, progress and file actions. Share only a confirmed
resource or version address. A temporary preview address grants no link
management or export rights.

### Link access

`Copy link` and `Share link` use the confirmed address. For private access,
explain that only the owner and invitees can open it. For a website alias,
show `Current version` and use the current address including a custom domain.
A fixed deployment keeps its address across later publications.

Offer `Manage access` only with permission. Identify the item and show its
confirmed audience. While unknown show `Checking access…`. Keep draft edits
during refresh. Remove access information immediately on revocation or when
the site changes.

| `Who can access` | Role behavior where supported |
| --- | --- |
| `Invited people` | Only the owner and invitees have access. Invited editors regain editing when leaving public Viewer access. |
| `Workspace members and invited people` | Require an explicit `Viewer` or `Editor` choice before saving. Explain that this replaces the previous workspace role. Invited editors can edit even with workspace Viewer access. |
| `Anyone with the link` | Public access starts as `Viewer`, including for invited editors. Offer role edits only after public access is confirmed. |

Show a separate role group only when roles are supported. Clear draft roles
when switching audiences. If access changed before a role-only edit, show
the refreshed access and require review before saving.

### Open, share and save files

Verify original or export access before handing a file to another app.
`Preview only` permits viewing and copying readable text. Omit original
file actions and retain permitted link actions. Respect changed permissions
even when the preview is already open. Stop preparation on leaving or
changing items. Prevent simultaneous exports and prioritize failures over
copy or save confirmations.

- **Android** offers `Share image` or `Share file` for an authorized original,
  including a readable local draft file. `Save image` or `Save file` uses
  the system picker. Show `File saved` once on the same preview if the system
  gives no confirmation.
- **Open with** on Android excludes unsafe or encrypted archives. For app
  packages (`.apk`, `.xapk`, `.apkm`, `.apks`) name the file and ask
  `Open app package?` before preparing it. Offer `Cancel` and `Open anyway`.
  Open other eligible files directly. Report `No app available to open this
  file.`, `Couldn’t open this file.` or `Couldn’t prepare this file to open.`
  at the originating preview or sheet.
- **iOS** uses the system share sheet for sending, saving to Files and opening
  in other apps. Download the original first if needed. `Share website link`
  shares the hosted site address.

## Verification

- Select messages and share a reply. Check excluded content, preview order,
  draft retention and return to the reading position.
- Check the `Anyone with the link` default in selection and Android reply
  previews. Choose a narrower audience and verify it on the confirmed link.
- Verify consent, automatic copy and recovery from a failed copy or
  uncertain creation.
- Change access and roles. Unconfirmed access blocks handoff until verified.
- Compare current and fixed website links after publication.
- Check preview-only files, revoked access, local uploads and package
  confirmation before external handoff.
- Confirm selected-option focus and reachable actions on a narrow screen
  with large text and long addresses.
