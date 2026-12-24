# Sharing and access

Conversation snapshots and artifacts share one adaptive link-visibility and
confirmed-link experience hosted in the
[shared adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs).

## Shared visibility scope and confirmed link

Keep the panel's insets aligned with the `16dp` `ListItem` text column for
headings, preview notes, status text, and the confirmed URL frame.

- **Audience selector:** One whole-row selectable radio group (`bodyLarge`
  label, wrapping `bodyMedium` explanation naming the source workspace). On
  open, reveal and keyboard-focus the currently selected option (after bottom
  sheet expansion so the footer stays visible). Options stay readable while
  submitting.
- **Confirmed URL & action slot:** Display the confirmed URL in a wrapping
  `bodyMedium` outlined `Surface` (`1dp` `OutlineVariant`, `12dp` corners,
  `12 × 8dp` padding) separately from editable draft choices. Scope edits take
  effect only after server confirmation. Use a filled `>= 88dp` primary action
  button measured across all localized resting/pending labels (`Creating
link…`, `Saving…`, `Checking…`) with a polite `bodyMedium` status region
  `8dp` above it (reserving up to 2 lines in pinned footers; scrolling longer
  status).
- **Clipboard feedback:** On Android 12L and earlier show `Link copied` on
  success (Android 13+ uses system clipboard confirmation). On clipboard write
  failure show `Couldn’t copy link.` in the open panel (or preview Snackbar for
  overflow `Copy link`) while keeping the address available for retry.
- **Uncertain scope save:** Show `Couldn’t confirm access.` in
  `OnSurfaceVariant`, relabel the displayed scope `Last confirmed access` until
  a confirmed save or fresh read, keep `Manage access` / `Save` available to
  recheck, and withhold link handoff until scope is confirmed.

## Conversation sharing

Open from the `⋮` overflow in a confirmed chat with shareable content (or from a single
reply's `Share reply`, which skips selection and opens Preview directly with
that reply and its preceding shareable prompt).

### Selection mode

Keep the chat in the same pane at its current reading anchor, crossfading the
app bar (`Close`, `N selected`, `Select all` / `Deselect all` `TextButton`) and
the composer's place (a note that only selected messages are included, the
audience menu, and a filled `Share` button, disabled at zero) over
[150ms](../../../mobile/design/shared/motion.md#in-place-transitions). Preserve the composer draft
and reading anchor on exit.

- Start with nothing selected. Eligible items are persisted delivered prompts,
  automation inputs, and visible persisted replies (excluding drafts, sending,
  queued, streaming, rejected, revoked, intermediate work, and legacy
  completion-only replies). `Select all` covers history present when selection
  opened without pulling in later arrivals. Skip messages containing
  [one-run attachments](conversation.md#sent-attachments) or file parts
  without a safe display target, including the preceding prompt when
  sharing a reply. A snapshot includes whole messages.
- Messages stay as they stand in the chat. Each becomes one `>= 48dp` toggle row
  named by its speaker and text, with a round `22dp` selection mark in the
  avatar's place: filled with a check when selected, an outline when not. A
  selected message lies on the selected state layer (`16dp` chat radius,
  reaching `8dp` past the text). Inner links and reply actions are off, so a tap
  always toggles the message.
- `Share` creates the link at once for the audience beside it (`Only me` until
  changed), and the confirmed link opens in the panel. While the original
  request is unconfirmed the button reads `Create link`, and the selection and
  audience stay as sent.

### Snapshot preview, creation, and access management

Sharing a single reply opens a preview first, because nothing in the chat marks
what it includes. Preview shows `Who can view` first (`Only me` default, `Workspace members`,
`Anyone with the link`), followed by the snapshot scope and the selected
messages in conversation order. The summary states that the snapshot includes
all choices, attachments, and linked artifacts in the selection and excludes
future messages.

- **Public projection parity:** Keep workspace file paths and skill names
  literal without uploading workspace files; keep private internal context,
  run provenance, and source identifiers hidden; show full wrapping trigger
  subjects (and workflow brief/name above attachment-only workflow triggers);
  show the same rendered image filename as the conversation.
- **Inline Options:** When interactive chat forms are enabled for the
  workspace, show the visible choice as read-only text. Keep link labels and
  image descriptions without adding hidden destinations. The selection affects
  the local preview only. Sharing includes the original message with all choices
  and internal card fields.
- **Static HTML previews:** In both sharing flows, show completed assistant
  `html-preview` blocks in place using the
  [conversation's static HTML rules](conversation-content.md#code-and-diagrams).
  Keep Preview read-only. Show source for user examples, ordinary code, and
  disabled or unavailable previews. The snapshot retains the original content
  so each viewer's own setting controls the shared page.
- **Creation & transitions:** `Create link` reconciles uncertain outcomes using
  the original share ID, selection, and audience under [shared write
  rules](../../../mobile/design/shared/state-and-feedback.md#write-results-and-reconciliation) . On
  confirmation the panel shows `Link created`: the address, then grouped rows
  for `Who can view` with the confirmed scope, `Copy link`, and `Share link`
  (when others can view). A new link is copied once as it opens. `Who can view`
  opens `Manage access` (a child panel level with [compact horizontal
  transition](../../../mobile/design/shared/motion.md#adaptive-panel-transitions)). Completed links
  also appear in Conversation Resources. Closing the panel returns to the chat.

## Artifact sharing, export, and access

| Action                   | Contract                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Copy link & Share link   | Use the confirmed server address for the resource and version; for private access explain that only the owner and invited people can open it.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| Manage access            | Available only with management permission; shows object, confirmed scope, and supported role/audience options; updates effective scope and address on confirmation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| Open with                | Verify original/export access (excluding `Preview only`, revoked access, and unsafe/encrypted archives). For Android app packages (`.apk`, `.xapk`, `.apkm`, `.apks`), show a [shared confirmation dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) naming the file (`Open app package?` / `Cancel` / `Open anyway`) before staging or handing off to an external app; cancelling aborts without leaving staged temp files. Non-package files open directly. Hand off a temporary read-only content grant with the resolved concrete media type (`Preparing to open…`), cancel/delete temp files on leave or error, and report `No app available to open this file.`, `Couldn’t open this file.`, or `Couldn’t prepare this file to open.` in the viewer or sheet Snackbar. |
| Share image & Share file | Verify original/export access; hand off readable local draft original or authorized remote original via temporary read-only content grant to Android's share chooser.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| Save image & Save file   | Confirm export access and save via Android's system file picker (`Saving file…`); show `File saved` once when still on that preview if no system confirmation is shown.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |

- For **website aliases**, show `Current version` and share the confirmed
  address, including a custom domain. For a fixed deployment, keep the
  selected version and its original address across later publications.
- **Access preloading & revalidation:** Prefetch link visibility when an
  interactive artifact preview becomes active (not on adjacent pager pages or
  Back underlays) and retain confirmed access in workspace session memory so
  reopening link controls displays actions immediately while revalidating
  quietly (`Checking access…` only when unconfirmed or after an unconfirmed
  save; clear immediately on revocation or site identity change; preserve open
  draft edits across revalidation).
- **Audience & role rules (`Who can access`):** Choices are `Invited people`
  (owner + individual invitees), `Workspace members and invited people`, and
  `Anyone with the link`. When roles are supported, show a second radio group
  (`Viewer` / `Editor`) under a `titleSmall` audience heading:
  - Switching to workspace access requires picking `Viewer` or `Editor` before
    enabling `Save` (explaining it replaces any previous workspace role).
  - Switching to `Anyone with the link` explains that public links start as
    `Viewer` (even for invited editors) and offers role changes only after
    public access is confirmed; leaving public `Viewer` explains that invited
    editors regain editing under `Invited people` (and can edit even with a
    `Viewer` workspace role).
  - Never carry a draft role across audiences; recheck scope and role before
    role-only writes (surfacing refreshed access without writing if changed).
  - For resources without role support, keep scope-only editing where
    authorized and omit role controls.
- **Export isolation:** Bind preparation to the initiating item, cancel if
  leaving or switching pages, disable concurrent export actions while
  preparing, prioritize export failures over `File saved` / copy notices, and
  honor `Preview only` downgrades by keeping permitted preview/link actions
  while disabling original exports.

## Verification

- Verify Conversation Share selection crossfade, draft/anchor retention,
  messages that keep their place as they become toggles, `Only me` default,
  snapshot scope, the panel after a created link, and child `Manage
access` Back.
- Open `Share reply` and `Share conversation` → `Preview` with an assistant
  visual between two paragraphs. Verify its position, scroll past it, and
  check that disabling HTML previews shows the source in the same place.
- Verify Artifact link prefetching, audience + role transitions (`Invited
people` ↔ `Workspace` ↔ `Anyone with the link`), uncertain-save
  `Last confirmed access` recovery, `Open with` confirmation-gated Android
  package handoff (cancel vs. confirm, non-package direct bypass, and
  `Preview only` / unsafe suppression), and clipboard failure handling on
  Android 12L and Android 13+.
- Verify keyboard focus on selected audience, wrapping copy, and action
  reachability at `320dp` / `200%` font scale and compact height in light and
  dark themes.
