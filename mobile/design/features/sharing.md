# Sharing and access

Conversation snapshots and artifact sharing keep link visibility explicit and
confirmed before handoff, using the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
on Android and native grouped modal sheets and system share sheets on iOS.

## Shared visibility scope and confirmed link

Both Android and iOS keep scope changes gated on server confirmation, copy newly
created conversation share links automatically with `Link copied` feedback, and
reconcile uncertain link-creation outcomes idempotently so retries never mint
duplicate links.

### Platform differences (Shared visibility scope and confirmed link)

- **Android:**
  - Keep the panel's insets aligned with the `16dp` `ListItem` text column for
    headings, preview notes, status text, and the confirmed URL frame.
  - **Audience selector:** One whole-row selectable radio group (`bodyLarge`
    label, wrapping `bodyMedium` explanation naming the source workspace). On
    open, reveal and keyboard-focus the currently selected option (after bottom
    sheet expansion so the footer stays visible). Options stay readable while
    submitting.
  - **Confirmed URL & action slot:** Display the confirmed URL in a wrapping
    `bodyMedium` borderless `GroupedRow` card (`26dp` corners, `16 × 15dp`
    padding) separately from editable draft choices. Scope edits take
    effect only after server confirmation. Use a filled `>= 88dp` primary action
    button measured across all localized resting/pending labels (`Creating
    link…`, `Saving…`, `Checking…`) with a polite `bodyMedium` status region
    `8dp` above it (reserving up to 2 lines in pinned footers; scrolling longer
    status).
  - **Clipboard feedback:** On Android 12L and earlier show `Link copied` on
    success (Android 13+ uses system clipboard confirmation). On clipboard write
    failure show `Couldn’t copy link.` in the open panel (or preview Snackbar
    for overflow `Copy link`) while keeping the address available for retry.
  - **Uncertain scope save:** Show `Couldn’t confirm access.` in
    `OnSurfaceVariant`, relabel the displayed scope `Last confirmed access`
    until a confirmed save or fresh read, keep `Manage access` / `Save`
    available to recheck, and withhold link handoff until scope is confirmed.
- **iOS:**
  - After link creation, `Manage link` opens a native inset-grouped modal
    `"Share chat"` sheet showing `Link ready` (`N selected`), the selectable
    footnote URL, a `Who can view` menu picker, `Copy link` / `Copied`,
    `Share…`, and footer
    `"Only the selected content is shared. New messages won’t be added."`.
  - Newly created links copy to the pasteboard automatically and display
    `Link copied` inline in the selection footer. Radio-group audience panels,
    `Last confirmed access` relabeling, and artifact access management sheets
    are currently Android-only.

## Conversation sharing

Both Android and iOS open conversation sharing from **`Share chat`** (`share-2`)
in a confirmed chat's overflow menu (and support single-reply sharing directly
from a reply's action bar).

### Selection mode

Both Android and iOS enter selection mode in place at the chat's current reading
anchor—preserving the composer draft and scroll anchor on exit—showing
`N selected` in the top bar, `Only selected messages are included`, an audience
selector, and primary `Share` (`Creating link…` while busy) in the composer's
slot. Messages remain in place as toggle rows highlighted on `state-selected`
(`16`-unit chat radius reaching `8` units past the text) with inner links and
reply actions disabled so every tap toggles selection.

#### Platform differences (Selection mode)

- **Android:**
  - Crossfades the app bar (`Close`, `N selected`, `Select all` / `Deselect all`
    `TextButton`) and the composer's place (note that only selected messages are
    included, audience menu, filled `Share` button disabled at zero) over
    [150ms](../shared/motion.md#in-place-transitions).
  - Starts with nothing selected. Eligible items are persisted delivered
    prompts, automation inputs, and visible persisted replies (excluding drafts,
    sending, queued, streaming, rejected, revoked, intermediate work, and legacy
    completion-only replies). `Select all` covers history present when selection
    opened without pulling in later arrivals. Skips messages containing
    [one-run attachments](conversation.md#sent-attachments) or file parts
    without a safe display target, including the preceding prompt when sharing a
    reply. A snapshot includes whole messages.
  - Each row is a `>= 48dp` toggle row named by its speaker and text, with a
    round `22dp` selection mark in the avatar's place (filled with a check when
    selected, outline when not).
  - Defaults the audience selector to **`Only me`** (options: `Only me`,
    `People in this workspace`, `Anyone with the link`). `Share` creates the
    link at once for the selected audience and immediately opens the
    `Link created` panel. While the original request is unconfirmed the button
    reads `Create link`, and the selection and audience stay as sent.
- **iOS:**
  - Top bar displays `N selected` and trailing `x` close button (without
    `Select all` / `Deselect all`); the inline footer places `Clear` at the
    trailing end beside `"Only selected messages are included"`.
  - Defaults the audience selector to **`Anyone with the link`**. Note an
    existing iOS copy mismatch: the footer audience menu lists
    `Anyone with the link`, `People in this workspace`, and `Only me`, whereas
    the closed button label and `Manage link` sheet label the workspace scope as
    `Workspace members`.
  - Gates link creation behind the account's AI data-sharing consent check
    before calling the server. Once created, the inline footer transforms in
    place to `Manage link`, `Copy link`, and `Share…` (locking message selection
    until dismissed) rather than opening a modal sheet immediately.

### Snapshot preview, creation, and access management

#### Platform differences (Snapshot preview, creation, and access management)

- **Android:**
  - Sharing a single reply opens a Snapshot Preview panel first, because nothing
    in the chat marks what it includes. Preview shows `Who can view` first
    (`Only me` default, `People in this workspace`, `Anyone with the link`),
    followed by the snapshot scope and the selected messages in conversation
    order. The summary states that the snapshot includes all choices,
    attachments, and linked artifacts in the selection and excludes future
    messages.
  - **Public projection parity:** Keep workspace file paths and skill names
    literal without uploading workspace files; keep private internal context,
    run provenance, and source identifiers hidden; show full wrapping trigger
    subjects (and workflow brief/name above attachment-only workflow triggers);
    show the same rendered image filename as the conversation.
  - **Inline Options:** When interactive chat forms are enabled for the
    workspace, show the visible choice as read-only text. Keep link labels and
    image descriptions without adding hidden destinations. The selection affects
    the local preview only. Sharing includes the original message with all
    choices and internal card fields.
  - **Static HTML previews:** In both sharing flows, show completed assistant
    `html-preview` blocks in place using the
    [conversation's static HTML rules](conversation-content.md#code-and-diagrams).
    Keep Preview read-only. Show source for user examples, ordinary code, and
    disabled or unavailable previews. The snapshot retains the original content
    so each viewer's own setting controls the shared page.
  - **Creation & transitions:** `Create link` reconciles uncertain outcomes
    using the original share ID, selection, and audience under
    [shared write rules](../shared/state-and-feedback.md#write-results-and-reconciliation).
    On confirmation the panel shows `Link created`: the address, then grouped
    rows for `Who can view` with the confirmed scope, `Copy link`, and
    `Share link` (when others can view). A new link is copied once as it opens.
    `Who can view` opens `Manage access` (a child panel level with
    [compact horizontal transition](../shared/motion.md#adaptive-panel-transitions)).
    If a retry confirms the original audience and the change is then rejected,
    keep the selected audience for editing. Back shows the confirmed audience
    and its link actions. A failed check alone leaves link availability unchanged.
    Completed links also appear in Conversation Resources. Closing the panel
    returns to the chat.
- **iOS:**
  - Single-reply sharing skips Snapshot Preview: tapping `share-2` in the reply
    action bar opens a direct 3-item menu—`Copy link for the workspace`,
    `Copy public link`, and `Share text…`. The two link actions pass through the
    AI data-sharing consent gate, create and copy the snapshot link directly
    with checkmark/haptic feedback, or present a `"Couldn't create a link"`
    alert on failure.
  - In multi-message selection mode, tapping `Manage link` in the post-create
    footer opens the grouped `"Share chat"` sheet to inspect the URL, update
    `Who can view` (`Anyone with the link`, `Workspace members`, `Only me`),
    copy the link, or open the system share sheet (`Share…`).

## Artifact sharing, export, and access

Both Android and iOS verify export/original access before handing any artifact
file to the OS share or save surface, honoring `Preview only` restrictions and
revoked access.

### Platform differences (Artifact sharing, export, and access)

- **Android:**

  | Action                   | Contract                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
  | ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
  | Copy link & Share link   | Use the confirmed server address for the resource and version; for private access explain that only the owner and invited people can open it.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
  | Manage access            | Available only with management permission; shows object, confirmed scope, and supported role/audience options; updates effective scope and address on confirmation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
  | Open with                | Verify original/export access (excluding `Preview only`, revoked access, and unsafe/encrypted archives). For Android app packages (`.apk`, `.xapk`, `.apkm`, `.apks`), show a [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs) naming the file (`Open app package?` / `Cancel` / `Open anyway`) before staging or handing off to an external app; cancelling aborts without leaving staged temp files. Non-package files open directly. Hand off a temporary read-only content grant with the resolved concrete media type (`Preparing to open…`), cancel/delete temp files on leave or error, and report `No app available to open this file.`, `Couldn’t open this file.`, or `Couldn’t prepare this file to open.` in the viewer or sheet Snackbar. |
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
- **iOS:**
  - Consolidates file sharing, saving to Files, and opening in external apps
    into the single iOS system share sheet from the preview toolbar (`share`
    labeled `Share or save to Files`, or `download` labeled
    `Download file to share or save` / `Downloading file` when the file is not
    yet cached locally). A preview-only grant allows viewing and text copying.
    Hide original file actions and keep preview bytes out of the shareable
    file cache. Use the latest permission after renewing a signed URL.
  - Hosted websites place `Share website link` (`share`) in the toolbar to share
    the site URL through the system share sheet.
  - Separate `Open with` / `Save file` commands, artifact link sharing, website
    alias vs. fixed deployment access controls, and `Manage access` (`Viewer` /
    `Editor` roles) are currently implemented on Android only.

## Verification

- Verify `Share chat` (`share-2`) entry, in-place transcript selection mode
  (`N selected`, `Only selected messages are included`, `state-selected` rows
  with inner links disabled, draft and reading-anchor retention), idempotent link
  creation, auto-copy (`Link copied`), and access-checked OS file export on both
  platforms.
- On Android:
  - Verify Conversation Share selection crossfade, `Select all` /
    `Deselect all`, `Only me` default, `People in this workspace` option,
    snapshot scope, the `Link created` panel after creation, and child
    `Manage access` Back. After an uncertain save, verify that a failed check
    keeps `Copy link` hidden and a successful check followed by a rejected
    change restores it for the confirmed audience.
  - Open `Share reply` (the `Preview` panel) and in-place `Share chat`
    selection mode with an assistant visual between two paragraphs. Verify its
    position, scroll past it, and check that disabling HTML previews shows the
    source in the same place.
  - Verify Artifact link prefetching, audience + role transitions (`Invited
    people` ↔ `Workspace` ↔ `Anyone with the link`), uncertain-save
    `Last confirmed access` recovery, `Open with` confirmation-gated Android
    package handoff (`Open app package?` cancel vs. confirm, non-package direct
    bypass, and `Preview only` / unsafe suppression), and clipboard failure
    handling on Android 12L and Android 13+.
  - After an uncertain artifact access change, verify a rejected retry shows
    red feedback but keeps link actions hidden until access is confirmed.
  - Verify keyboard focus on selected audience, wrapping copy, and action
    reachability at `320dp` / `200%` font scale and compact height in light and
    dark themes.
- On iOS:
  - Verify `Anyone with the link` default audience, `Clear`, AI data-sharing
    consent gate before link creation, inline post-create footer transition
    (`Manage link` / `Copy link` / `Share…`), and grouped `"Share chat"` sheet
    (`Link ready`, selectable URL, `Who can view`,
    `"Only the selected content is shared. New messages won’t be added."`).
  - Verify the direct 3-item reply share menu (`Copy link for the workspace`,
    `Copy public link`, `Share text…`) and `"Couldn't create a link"` error
    alert.
  - Verify consolidated toolbar `"Share or save to Files"` /
    `"Download file to share or save"` and `Share website link` export, plus
    hiding download/share on preview-only files, including after a change
    in permission. Verify user uploads still offer sharing.
