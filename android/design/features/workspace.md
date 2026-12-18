# Workspace entry and access

Use the [full-screen entry layout](../shared/layout-and-navigation.md#full-screen-entry-screens)
for branded entry, access, and sign-out screens. The workspace home and
toolbar are defined in [Inbox](inbox.md#home-toolbar).

## Clerk sign-in

Use the SDK's native `AuthView` for sign-in, sign-up, code entry, multi-step
verification, and account recovery. Center the view and cap it at the
smaller of usable safe width and 396dp, accounting for the SDK's 18dp side
padding inside the 360dp content target. At a usable width of 412dp the
view leaves 8dp at each outer edge. Include the existing Clerk toolbar
spacing in the brand offset.

Map the SDK field surface and text to `Surface` / `OnSurface`, its
outline to `Outline`, focus and primary action to the theme accent,
and errors to `Error`. Use SDK-owned form components, dimensions,
rounding, errors, transitions, and external authorization. A confirmed
session leads to workspace preparation or the active authorized workspace.

App-side acceptance covers the centered limit, safe brand position, 64dp
standard and 40dp compact mark in both themes, retained step and input
focus on IME changes, and Back dismissing the IME before returning within
Clerk. The target for a short landscape window at 200% text with IME is
a fixed brand and Back with independently scrolling body and visible
focused field, errors and action. v527 treated this target as SDK-dependent
because the audited `AuthView` had no public body scroll configuration.
Give the whole SDK view a bounded window.

[Clerk AuthView](https://clerk.com/docs/android/reference/views/authentication/auth-view) · [Android auth setup](../../AUTHENTICATION.md)

## Restore or select a workspace

| Condition                          | Screen and behavior                                                                                                                                                                                                                                                                                                                                                                                                                           |
| ---------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| App launch                         | Use Android SplashScreen for brief local initialization. Restore the known signed-in account and start session renewal in the background. Show Clerk when sign-in or verification is required. Explain a terminal initialization failure.                                                                                                                                                                                                     |
| Active workspace restored          | Apply local appearance and resume the last page with available account- and access-scoped persisted data. Verify access and sync in the background. Use the destination's own loading and access recovery.                                                                                                                                                                                                                                    |
| Signed in, no active workspace     | Show `Preparing workspace…` and read memberships, pending workspace invitations, and organization-creation eligibility for this session. When pending invitations exist, always show the picker so the user can accept an invitation or pick/create a workspace. With no invitations and one membership on initial entry, auto-select that workspace. With no invitations, no memberships, and creation enabled on initial entry, automatically create and activate the localized default workspace (`My Workspace`) using a deterministic slug matching iOS, converging with any racing device on slug conflict. Otherwise show the picker or the confirmed empty-access screen.                                                                        |
| Pick, join, or create              | Show pending invitations above any accessible workspaces, with `Create workspace` (when permitted) and `Sign out` below. Tapping an invitation accepts it and activates the workspace; tapping a workspace opens it; tapping `Create workspace` creates and activates a new workspace. Full rows open preparation and block duplicate submission until Clerk establishes the session. Show the shared delayed progress and then the workspace's cache or list loading. On failure return to the picker, place the error below actions and restore focus to the attempted row.                                                                                                                                                                          |
| Confirmed empty membership         | When initial automatic creation is not permitted, fails, or follows access removal / a manual check, show `No workspace access yet`. Offer `Create workspace` as the filled primary action when creation is permitted, with `Check workspaces` and `Sign out` as secondary text actions; when creation is not permitted, keep `Check workspaces` as the filled primary action and `Sign out` as secondary. Show failures below the action group.                                                                                                                                                                                                                                                                                           |
| Membership read failure            | Until there is an active workspace, use shared ongoing backoff. Show `Couldn’t load your session or workspace` and `Sign out` on the third consecutive recoverable failure while retries continue in the foreground, or immediately on terminal read failure. A successful read goes to the current membership result. Once in the workspace, list reads use the list's own feedback.                                                         |
| Confirmed loss of workspace access | Remove the affected content on confirmation. Show `Workspace access lost` with `Check access` and `Sign in again`. Keep other authorized workspaces available and use their normal reads when selected.                                                                                                                                                                                                                                       |

The full-screen picker uses the default Settings group container
(`SurfaceContainerLow`, 16dp outer radius, 1dp `OutlineVariant` border and
row separators), scrollable contents, and left-aligned workspace names.
Whole-row targets share the workspace list-row specification: at least 56dp
high, [ListItem padding](../shared/components.md#list-rows), a 40dp circular avatar,
12dp spacing, `bodyLarge` (16/24sp) wrapping names, and a default 24dp
trailing chevron. Keep the initiating control and focus while an access or
membership check runs. Place failure and recovery copy in the same feedback slot.

## Cold-start entry and readiness

After local recovery identifies the account and active workspace, show all
applicable navigation and let the user open it while access verification
and initialization run. Use [shared read rules](../shared/state-and-feedback.md#content-reads)
inside each destination. Render matching authorized cached content immediately.
If the cache is absent use its existing skeleton timing. Wait for an actual
empty result before showing empty. On confirmed revocation apply access recovery.
For an interrupted active session or terminal workspace preparation failure,
keep Sign out available. Returning to the foreground can reopen preparation
for the same session and workspace.

| Entry                                                        | During preparation                                                                                                                                                                                                                                                                                                                                                               |
| ------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace search hub (All, Artifacts, Workflows, Connectors) | Actionable from the first workspace frame via the Home search pill. Open immediately on `All` with query entry and local matches, and allow switching to `Artifacts`, `Workflows`, or `Connectors` with cache or a skeleton and browseable cached detail. Create (`New`), enable, connect, authorize and artifact operations remain in their slots and are disabled until ready. |
| Settings and Settings subpages                               | Open immediately. Apply the account, balance and Instructions read rules. Save and remote account switching wait for prerequisites.                                                                                                                                                                                                                                              |
| Switch workspace and New Project                             | Open their panel or form, show available information and allow name entry. Submission waits for readiness.                                                                                                                                                                                                                                                                       |
| New chat                                                     | Open a normal new chat on tap. The composer is visible, focusable and editable on its first frame. A system share during cold start opens New Chat on the first workspace frame, populates shared text and locally staged attachment cards during workspace preparation, and begins remote uploads once workspace access is verified.                                            |
| Existing chat                                                | A matching cached row can be opened as soon as it appears. Show matching local history immediately or the normal history loader. Show the editable composer on the first frame in both cases.                                                                                                                                                                                    |
| For You                                                      | Appears with the [confirmed Inbox result](for-you.md#inbox-entry), including a usable empty result. Once available, the row opens immediately and its content uses its own read state.                                                                                                                                                                                           |

The composer keeps Send in place, disabled during preparation. New and
existing chats use the same `+` rule: open the panel as soon as at least
one option meets its own prerequisites. Disable the unavailable items in
place. When no option is ready, keep `+` in place disabled. For example,
attachments can become ready after access is verified and selection and
upload are safe, before other initialization finishes. Draft text is saved
locally. When startup settles, enable each action under its normal condition
in the same slot. Retain route, scroll, draft, focus, cursor or selection,
keyboard, and layout. Send only on the user's action. Opening a new chat in
a ready workspace follows the usual rules, with `+` available on an
empty draft and Send disabled. A system share received while signed out or
choosing a workspace stays pending in memory until the user enters an active
workspace in the same session, and is discarded on sign-out, access loss, or
process exit.

## Workspace identity and switching

Reuse the same workspace avatar identity in the toolbar, switcher,
post-sign-in list, and Settings. Personal space is a workspace. Center-crop
uploaded art to the circular frame. With no upload, select from Web's eight
brand textures by the workspace palette. Keep the chosen texture across
light and dark. Overlay the first letter, number, or written character,
skipping leading emoji and symbols. A generated name or no usable
character uses the texture alone. Size the initial at 44% of the avatar
diameter for wide glyphs and 50% otherwise, converted to sp at the current
font scale. On uploaded artwork load failure, use the themed neutral surface
and cap the proportional size at 16sp. Use `SemiBold` (600) and `0sp` tracking
in both variants. Announce the switch action and the full current workspace name.

The toolbar Logo is circular and has the same visible and touch diameter as
the [search bar](../shared/components.md#search-bars-and-filters). Use a 2dp
focus outline offset 2dp outwards. The switcher uses the shared workspace
list-row presentation (40dp circular avatars, 56dp minimum height, shared
[ListItem padding](../shared/components.md#list-rows), 12dp spacing, `bodyLarge` wrapping
names, and a 24dp trailing selection mark or centered 20dp switching
progress slot) in the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs).
It opens on release with the default ripple clipped to the
circle. Use the same panel from Settings. Current workspace uses the shared
selected-row treatment.

The switcher refreshes memberships, pending invitations, and creation eligibility
when opened. Existing workspaces appear first, followed by an optional divider and
pending invitations (40dp circular avatar, wrapping workspace name, trailing `Join`
label or 20dp progress indicator while joining), followed by an optional divider
and `Create workspace` (40dp leading slot with a centered 24dp add icon, 20dp
progress indicator while creating) when the user may create workspaces.

Selecting a different authorized workspace, joining a pending invitation, or
creating a workspace switches the session scope. On confirmation, update Logo,
list, search and appearance together, show available new-scope cache and sync.
Focus the new Logo. On failure retain the original workspace and open panel,
with the matching inline failure message (`Couldn’t switch to this workspace.`,
`Couldn’t join this workspace.`, or `Couldn’t create a workspace.`) in the
panel's operation feedback position. Membership revocation leads to access
recovery. Selecting the current workspace or cancelling closes the panel
and returns focus to its trigger. Switching back restores that workspace's
draft and scoped view.

## Sign out and reauthenticate

Use the shared [confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
from Settings and workspace entry. Cancel returns focus to the original
action. On confirmation, keep progress in the entry layout and prevent a
duplicate action. After Clerk confirms sign-out, show sign-in. Chat and
draft data remain scoped to the original account. On failure return to
the initiating page and explain the result.

## Acceptance scenarios

- Sign in with no memberships, no pending invitations, and creation enabled:
  verify automatic creation and activation of the localized default workspace,
  including convergence when a racing device creates the deterministic slug
  first. With pending invitations, verify invitations appear above existing
  workspaces without automatic creation, and joining activates the workspace.
  With no memberships and creation disabled, verify the empty recovery screen
  keeps `Check workspaces` and `Sign out` available without a browser fallback.
- Open the workspace switcher from both the toolbar Logo and Settings with
  pending invitations and workspace creation enabled. Verify pending
  invitations join and activate, `Create workspace` creates and activates a
  new workspace, and failures show inline feedback while keeping the original
  workspace active.
- Hold startup after the account and active workspace are restored. Open the
  workspace search hub and switch across `All`, `Artifacts`, `Workflows`, and
  `Connectors`, plus Settings, the workspace picker and the New Project form.
  Repeat a hub tab open with and without cache, then release startup in the
  destination. Check the original route, stable controls (including disabled
  `New` in `Workflows`), and readiness.
- Open New Chat before initialization completes. Focus and enter a draft.
  Open a cached chat that has history and one that lacks it. Verify the
  editable composer and appropriate history for each. Release attachment
  readiness, then full readiness. Check `+`, Send, text, selection, focus
  and keyboard in place.
- Verify cached empty and nonempty Inbox and an initial network-only load.
  Check For You opening with cached cards, skeleton, and confirmed empty.
- Switch with a pending read. Verify each workspace's content, branding,
  appearance and draft stay scoped. Fail the switch and check the inline
  panel status. Revoke access and verify the affected cache is removed.
- Observe the first, third, and subsequent membership failures with no active
  workspace. Verify background retry while visible and correct empty or
  picker routing on success.

## Sensitive actions

Before granting access or connecting an account, ask the API whether the current
session needs verification. Only Team workspaces with the policy enabled require
a challenge after ten minutes. Use Clerk's prebuilt native reverification screen
so users can verify with passkeys, biometrics, or any other Clerk-configured
factor instead of a custom code dialog. Share one active challenge across
concurrent requests in the same workspace, and refresh the session credential on
completion. Cancelling, backgrounding, changing workspace, or a failed challenge
must leave the requested access unchanged and return initiating controls to
their idle state without stalling. Revocation remains available.
