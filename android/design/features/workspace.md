# Workspace entry and access

Use the [full-screen entry
layout](../shared/layout-and-navigation.md#full-screen-entry-screens) for
branded sign-in, workspace preparation/selection, empty-access, access recovery,
and sign-out screens: one layout, with the wordmark at the top leading edge and
the content leading-aligned at the readable width. The Inbox header, with its
workspace switcher, is defined in [Inbox](inbox.md#home-toolbar).

## Sign-in

Use the sign-in SDK's native authentication view for sign-in, sign-up, code
entry, multi-step verification, and account recovery. Center the view inside a
`396dp` maximum safe width (accounting for the SDK's `18dp` side padding around
the `360dp` content column) and include the SDK toolbar spacing in the brand
top offset.

Map the field surface to `FieldFill` and its text to `OnSurface`, focus and
primary actions to `Primary`, and errors to `Error`, so the SDK's provider
buttons read as the app's neutral tonal provider buttons and its `Continue` as
the amber primary. Keep SDK-owned components, transitions, and external
authorization intact. Keep the whole SDK view inside a bounded safe window so
IME changes preserve the current step and focus and Back dismisses the keyboard
before stepping back inside sign-in.

## Restore or select a workspace

| Condition                          | Screen and behavior                                                                                                                                                                                                                                                                                                                                                                                                                |
| ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| App launch                         | Use Android SplashScreen for brief startup. Restore the signed-in account and renew the session in the background. If initialization fails without a session, show `Try again`. Route to sign-in when authentication is required. While restoring, show the wordmark and, after the usual delay, `Restoring your session…`.                                                                                                        |
| Active workspace restored          | Apply local appearance and resume the last destination with scoped persisted data while verifying access and syncing in the background.                                                                                                                                                                                                                                                                                            |
| Signed in, no active workspace     | Show `Preparing workspace…` and read memberships, pending invitations, and workspace creation eligibility. Always show the picker if pending invitations exist; otherwise auto-select a sole membership, or auto-create and activate the localized default workspace (`My Workspace`) when creation is permitted (converging cleanly if another device creates it concurrently). Otherwise show the picker or empty-access screen. |
| Pick, join, or create              | Show pending invitations above accessible workspaces, with `Create workspace` (when permitted) and `Sign out` below. Tapping an invitation joins and activates it; tapping a workspace opens it; tapping `Create workspace` creates and activates one. Block duplicate submission while the session settles; on failure return to the picker, place the error below actions, and restore focus to the attempted row.               |
| Confirmed empty membership         | When initial creation is unavailable, fails, or follows access removal / manual check, show `No workspace access yet`. Offer filled `Create workspace` when permitted, then tonal `Check workspaces` and `Sign out`; otherwise tonal `Check workspaces` and `Sign out` (as iOS's `Refresh workspaces` / `Sign out`).                                                                                                         |
| Membership read failure            | While no workspace is active, use [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries). Show `Couldn’t load your session or workspace` and `Sign out` on the third consecutive recoverable failure (continuing retries) or immediately on terminal failure.                                                                                                                                                 |
| Confirmed loss of workspace access | Clear affected content and caches on confirmation. Show `Workspace access lost` with `Check access` and `Sign in again`, keeping other authorized workspaces accessible when selected.                                                                                                                                                                                                                                             |

The full-screen workspace picker follows iOS's workspace sign-in
(`WorkspaceSignInView`): each invitation and workspace is its own neutral tonal
button in the sign-in provider style (`OkouProviderButtonStyle`: `TonalFill`,
`14dp` corners, `>= 52dp` high, `16dp` × `12dp` padding, `12dp` apart), with the
`40dp` circular avatar, `12dp` gap, wrapping `bodyLarge` medium name, and a
`16dp` `chevron-right` in `OnSurfaceVariant` (an invitation reads `Join <name>`
and ends in no label; amber marks only a primary commit). Under the title,
`Continue with one of your workspaces.` says what the list is for. Invitations
and workspaces are one stack with no group titles: `Join` already tells them
apart.

Entry actions stack full width, `12dp` apart, below the rows: the filled amber
button only for the page's one commit (`Create workspace` on the empty-access
screen) and neutral tonal buttons for the rest (`Check workspaces`, `Check
access`, `Create workspace` beside existing workspaces, `Sign out`, `Sign in
again`). Under them, progress (`Checking workspaces…`) reads in `bodyMedium`
`OnSurfaceVariant`; a failure reads in `bodySmall` `Error` behind a `16dp`
`circle-alert`, as iOS sign-in shows its errors. Both are polite live regions,
and neither moves the buttons above them. The error page carries a round
`user-x` mark and, while the read is retried, `Trying again automatically. Check
your connection.`

## Cold-start entry and readiness

Once local recovery identifies the account and active workspace, show workspace
navigation immediately while access verification and initialization complete in
the background. Render matching cached content right away (or use the shared
`250ms` skeleton when uncached), and wait for confirmed emptiness before
showing empty states. Keep `Sign out` reachable if startup hits an interrupted
session or terminal preparation failure.

| Entry                           | Behavior during workspace preparation                                                                                                                                                                                                  |
| ------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace search hub & catalogs | Open immediately from the Home search pill (`All` shows local matches; `Artifacts`, `Workflows`, `Connectors`, `Computers` show cache or skeleton). Keep `New`, connect, authorize, and export controls disabled in place until ready. |
| Settings & subpages             | Open immediately; remote writes and account switching wait for readiness.                                                                                                                                                              |
| Switch workspace & New project  | Open their menu or dialog and allow typing; submission waits for readiness.                                                                                                                                                            |
| New chat & system share         | Open immediately with an editable composer. System shares during startup populate shared text and locally staged attachments right away and start remote uploads once access confirms.                                                 |
| Existing chat                   | Cached rows open immediately with local history (or skeleton) and an editable composer on the first frame.                                                                                                                             |
| For You                         | Leads the list from the first frame and loads its feed independently.                                                                                                                                                                  |

In New and existing chats, keep `Send` disabled in place during preparation;
enable `+` as soon as at least one Chat options entry meets its prerequisites
(disabling unready items in place, or keeping `+` disabled when none are
ready). Preserve route, scroll, draft, focus, cursor, and keyboard when
readiness settles, and send only on explicit user action. System shares
received while signed out or picking a workspace stay pending in memory until
entering an active workspace in the same session, and discard on sign-out,
access loss, or process exit.

## Workspace identity and switching

Reuse one workspace logo identity across the Inbox header switcher, the
switcher menu, the post-sign-in picker, and Settings (personal space is a
workspace):

- Draw the logo as iOS `OkouWorkspaceLogo`: a rounded square whose corners are
  a quarter of its size (people stay round). Center-crop uploaded artwork to
  that frame, showing the neutral `FillHover` tile while it loads or until the
  workspace itself is known (never the default mark first). A loaded upload has
  no tile behind it, so transparent artwork sits on the surface. An upload that
  fails to load falls back to the workspace's own default mark. Without uploaded art,
  use the matching brand texture for the workspace palette (constant across
  light and dark) overlaid with the first letter, digit, or written character
  (skipping leading emoji/symbols; texture alone for generated/unusable names).
- Size the monogram per [typography
  exceptions](../shared/foundations.md#registered-typography-exceptions) (`44%`
  diameter for wide glyphs, `50%` otherwise, SemiBold `0sp` tracking).
- The Inbox header switcher clips the `28dp` logo to a circle (iOS
  `OkouWorkspaceGlassLogo`), concentric in a `48dp` flat
  [floating circle](../shared/components.md#floating-controls) beside the
  `titleMedium` workspace name, as one control with a full-pill `2dp` focus
  outline offset `2dp` outward and a ripple clipped to the pill (accessible
  name `Switch workspace, <name>`).
- The switcher opened from the Inbox header is a menu anchored to it, as on iOS:
  `48dp` rows with the `28dp` logo, the name `12dp` after it, and the check on
  the current workspace. It refreshes memberships, pending invitations, and
  creation eligibility on open.
- Order: workspaces, separator, pending invitations (`Join`), separator,
  `Create workspace` (`plus` on the logos' axis, when permitted). A spinner takes
  the trailing slot of the row being opened, and the menu stays until it settles.
- Confirming a switch, join, or creation updates avatar, list, search, and
  appearance together and moves focus to the header switcher. Failure keeps the
  original workspace and the menu open with the message under its rows
  (`Couldn’t switch to this workspace.`, `Couldn’t join this workspace.`, or
  `Couldn’t create a workspace.`). Switching back restores that workspace's
  scoped view and draft.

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
[shared confirmation
dialog](../shared/components.md#menus-panels-and-confirmation-dialogs). Cancel
restores focus to the trigger. Confirming signs out only the current account on
this device. Show progress in the entry layout and block duplicates. Keep drafts
scoped to their original account. Open the remaining account's workspace flow if
the provider selects one, otherwise return to sign-in. If sign-out fails and the
session remains active, return to the initiating page with inline error
feedback. Keep any pending workspace access check running so Settings becomes
usable when verification completes.

Inside the [native account profile](settings.md#account-and-security), Clerk
handles its own sign-out, account switching and deletion prompts. When the
active session ends or changes, close the previous profile and workspace and
show sign-in or the new account's workspace flow.

## Verification

- Verify the picker's provider-style rows, the tonal/filled action stack, and
  the failure line against iOS workspace sign-in in light/dark.
- Verify cancellation, failure recovery and sign-out with two accounts. Keep the
  other account signed in and retire the previous workspace on a switch.
- Verify first sign-in auto-creation (including concurrent race convergence),
  invitation-first picker routing, empty-access recovery, and ongoing backoff
  on membership failures.
- Verify cold-start responsiveness across Workspace Search, Settings, New Chat,
  cached existing chats, and incoming system shares before readiness settles.
- Verify workspace switching, joining, creation, inline switch failures,
  access-loss cache clearing, and Team sensitive-action reverification in
  light/dark themes, compact height, and `200%` font scale.
