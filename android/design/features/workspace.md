# Workspace entry and access

Use the [full-screen entry layout](../shared/layout-and-navigation.md#full-screen-entry-screens)
for branded sign-in, workspace preparation/selection, empty-access, access
recovery, and sign-out screens. The workspace home toolbar is defined in
[Inbox](inbox.md#home-toolbar).

## Sign-in

Use the sign-in SDK's native authentication view for sign-in, sign-up, code
entry, multi-step verification, and account recovery. Center the view inside a
`396dp` maximum safe width (accounting for the SDK's `18dp` side padding around
the `360dp` content column) and include the SDK toolbar spacing in the brand
top offset.

Map field surface and text to `Surface` / `OnSurface`, outlines to `Outline`,
focus and primary actions to `Primary`, and errors to `Error`. Keep SDK-owned
components, transitions, and external authorization intact. Keep the whole SDK
view inside a bounded safe window so IME changes preserve the current step and
focus and Back dismisses the keyboard before stepping back inside sign-in.

## Restore or select a workspace

| Condition                          | Screen and behavior                                                                                                                                                                                                                                   |
| ---------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| App launch                         | Use Android SplashScreen for brief startup. Restore the signed-in account and renew the session in the background. If initialization fails without a session, show `Try again`. Route to sign-in when authentication is required. |
| Active workspace restored          | Apply local appearance and resume the last destination with scoped persisted data while verifying access and syncing in the background.                                                                                                               |
| Signed in, no active workspace     | Show `Preparing workspace…` and read memberships, pending invitations, and workspace creation eligibility. Always show the picker if pending invitations exist; otherwise auto-select a sole membership, or auto-create and activate the localized default workspace (`My Workspace`) when creation is permitted (converging cleanly if another device creates it concurrently). Otherwise show the picker or empty-access screen. |
| Pick, join, or create              | Show pending invitations above accessible workspaces, with `Create workspace` (when permitted) and `Sign out` below. Tapping an invitation joins and activates it; tapping a workspace opens it; tapping `Create workspace` creates and activates one. Block duplicate submission while the session settles; on failure return to the picker, place the error below actions, and restore focus to the attempted row. |
| Confirmed empty membership         | When initial creation is unavailable, fails, or follows access removal / manual check, show `No workspace access yet`. Offer filled `Create workspace` when permitted (with `Check workspaces` and `Sign out` as secondary `TextButton`s); otherwise make `Check workspaces` the filled primary action and `Sign out` secondary. |
| Membership read failure            | While no workspace is active, use [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries). Show `Couldn’t load your session or workspace` and `Sign out` on the third consecutive recoverable failure (continuing retries) or immediately on terminal failure. |
| Confirmed loss of workspace access | Clear affected content and caches on confirmation. Show `Workspace access lost` with `Check access` and `Sign in again`, keeping other authorized workspaces accessible when selected.                                                              |

The full-screen workspace picker uses the Settings group container
(`SurfaceContainerLow`, `16dp` corners, `1dp` `OutlineVariant` border and
dividers) with scrollable rows matching the workspace list row (`>= 56dp` high,
`ListItem` padding, `40dp` circular avatar, `12dp` gap, wrapping `bodyLarge`
name, `24dp` trailing chevron).

## Cold-start entry and readiness

Once local recovery identifies the account and active workspace, show workspace
navigation immediately while access verification and initialization complete in
the background. Render matching cached content right away (or use the shared
`250ms` skeleton when uncached), and wait for confirmed emptiness before
showing empty states. Keep `Sign out` reachable if startup hits an interrupted
session or terminal preparation failure.

| Entry                           | Behavior during workspace preparation                                                                                                                                                  |
| ------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace search hub & catalogs | Open immediately from the Home search pill (`All` shows local matches; `Artifacts`, `Workflows`, `Connectors`, `Computers` show cache or skeleton). Keep `New`, connect, authorize, and export controls disabled in place until ready. |
| Settings & subpages             | Open immediately; remote writes and account switching wait for readiness.                                                                                                              |
| Switch workspace & New Project  | Open their panel or form and allow typing; submission waits for readiness.                                                                                                             |
| New chat & system share         | Open immediately with an editable composer. System shares during startup populate shared text and locally staged attachments right away and start remote uploads once access confirms. |
| Existing chat                   | Cached rows open immediately with local history (or skeleton) and an editable composer on the first frame.                                                                             |
| For You                         | Appears once Inbox has a usable result (cache or network confirmation), then loads its feed independently.                                                                             |

In New and existing chats, keep `Send` disabled in place during preparation;
enable `+` as soon as at least one Chat options entry meets its prerequisites
(disabling unready items in place, or keeping `+` disabled when none are
ready). Preserve route, scroll, draft, focus, cursor, and keyboard when
readiness settles, and send only on explicit user action. System shares
received while signed out or picking a workspace stay pending in memory until
entering an active workspace in the same session, and discard on sign-out,
access loss, or process exit.

## Workspace identity and switching

Reuse one workspace avatar identity across the Home toolbar, switcher,
post-sign-in picker, and Settings (personal space is a workspace):

- Center-crop uploaded artwork to the circular frame. Without uploaded art,
  use the matching brand texture for the workspace palette (constant across
  light and dark) overlaid with the first letter, digit, or written character
  (skipping leading emoji/symbols; texture alone for generated/unusable names).
- Size the monogram per [typography exceptions](../shared/foundations.md#registered-typography-exceptions)
  (`44%` diameter for wide glyphs, `50%` otherwise, SemiBold `0sp` tracking;
  on failed artwork load, fall back to a neutral surface with a `16sp` cap).
- The Home toolbar avatar matches the search bar's visible and touch diameter
  with a `2dp` focus outline offset `2dp` outward and circular ripple.
- Opening the switcher from the toolbar or Settings uses the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with workspace list rows (`40dp` avatar, `>= 56dp` height, `24dp` trailing
  selection mark or centered `20dp` progress spinner while switching), refreshing
  memberships, pending invitations, and creation eligibility on open.
- Order: existing workspaces (current workspace highlighted), optional divider
  + pending invitations (`Join` label / spinner), optional divider +
  `Create workspace` (`add` icon in `40dp` slot / spinner when permitted).
- Confirming a switch, join, or creation updates avatar, list, search, and
  appearance together and moves focus to the toolbar avatar. Failure keeps the
  original workspace and panel open with inline feedback (`Couldn’t switch to
  this workspace.`, `Couldn’t join this workspace.`, or `Couldn’t create a
  workspace.`). Switching back restores that workspace's scoped view and draft.

## Sensitive actions

Before granting sensitive access or connecting an account, check whether the
workspace requires session reverification (Team workspaces with the policy
enabled require a challenge after ten minutes). Present the sign-in SDK's
prebuilt native reverification flow (supporting passkeys, biometrics, and
configured factors) rather than a custom code dialog. Share one active
challenge across concurrent requests in the same workspace and refresh the
session credential on completion. Cancelling, backgrounding, switching
workspaces, or failing verification leaves access unchanged and returns
initiating controls to idle without stalling. Revocation stays available.

## Sign out and reauthenticate

Confirm `Sign out` from the Settings overview or workspace entry using the
[shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).
Cancel restores focus to the trigger. Confirming signs out only the current
account on this device. Show progress in the entry layout and block duplicates.
Keep drafts scoped to their original account. Open the remaining account's
workspace flow if the provider selects one, otherwise return to sign-in.
If sign-out fails and the session
remains active, return to the initiating page with inline error feedback.
Keep any pending workspace access check running so Settings becomes usable
when verification completes.

Inside the [native account profile](settings.md#account-and-security), Clerk
handles its own sign-out, account switching and deletion prompts. When the
active session ends or changes, close the previous profile and workspace and
show sign-in or the new account's workspace flow.

## Verification

- Verify cancellation, failure recovery and sign-out with two accounts. Keep
  the other account signed in and retire the previous workspace on a switch.
- Verify first sign-in auto-creation (including concurrent race convergence),
  invitation-first picker routing, empty-access recovery, and ongoing backoff
  on membership failures.
- Verify cold-start responsiveness across Workspace Search, Settings, New Chat,
  cached existing chats, and incoming system shares before readiness settles.
- Verify workspace switching, joining, creation, inline switch failures,
  access-loss cache clearing, and Team sensitive-action reverification in
  light/dark themes, compact height, and `200%` font scale.
